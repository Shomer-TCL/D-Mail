"""Black-box Android 11 smoke on the ephemeral CI device, not a handset."""
import os
import re
import sys
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = sys.argv[1]
if os.environ.get("DMAIL_MAX_DEBUG_TRIAL") == "1":
    assert PACKAGE == "com.shomer.email.gefilte.debug"
else:
    assert PACKAGE in {"com.shomer.email", "com.shomer.email.plus", "com.shomer.email.pro", "com.shomer.email.gefilte"}
DUMP_PATH = "/data/local/tmp/shomer-e2e.xml"
assert os.environ.get("ANDROID_SERIAL") == "emulator-5554"


def adb(*args):
    return subprocess.check_output(("adb", *args), text=True, timeout=25).strip()


def shell(*args):
    return adb("shell", *args)


def start(*args):
    output = shell("am", "start", "-W", *args)
    assert "Status: ok" in output and "Error:" not in output, output


def key(name):
    shell("input", "keyevent", "KEYCODE_" + name)


def snapshot():
    shell("rm", "-f", DUMP_PATH)
    shell("uiautomator", "dump", DUMP_PATH)
    return [
        node.attrib for node in ET.fromstring(adb("exec-out", "cat", DUMP_PATH)).iter("node")
        if node.get("package") == PACKAGE
    ]


def resource(nodes, name):
    return [node for node in nodes if node.get("resource-id", "").endswith(":id/" + name)]


def wait_until(what, condition, seconds=30):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            nodes = snapshot()
        except (ET.ParseError, subprocess.SubprocessError):
            time.sleep(0.4)
            continue
        if condition(nodes):
            return nodes
        time.sleep(0.4)
    try:
        print("resumed:", [line.strip() for line in shell("dumpsys", "activity", "activities").splitlines()
                           if "ResumedActivity" in line][:2])
        shell("rm", "-f", DUMP_PATH)
        print(subprocess.run(("adb", "shell", "uiautomator dump " + DUMP_PATH + " 2>&1"), text=True,
                             timeout=25, stdout=subprocess.PIPE).stdout.strip())
        for node in ET.fromstring(adb("exec-out", "cat", DUMP_PATH)).iter("node"):
            if node.get("text") or node.get("resource-id"):
                print("screen:", node.get("package", ""), node.get("resource-id", "").rsplit("/", 1)[-1],
                      node.get("class", "").rsplit(".", 1)[-1], repr(node.get("text", "")[:60]))
    except Exception as error:
        print("screen not readable:", error)
    raise AssertionError(f"Timed out waiting for {what}")


def launcher():
    # The launcher entry has no CATEGORY_DEFAULT, so an implicit "am start -p" cannot
    # resolve it; ask the package manager for the component instead.
    found = shell("cmd", "package", "resolve-activity", "--brief",
                  "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", PACKAGE)
    components = [line.strip() for line in found.splitlines() if line.strip().startswith(PACKAGE + "/")]
    assert components, "No launcher activity for " + PACKAGE + ":\n" + found
    start("-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", components[-1])


def hide_soft_keyboard():
    # TCL flip phones type on a hardware keypad and have no on-screen keyboard. The emulator's
    # soft keyboard takes most of a small screen and pushes the lower fields out of the dump.
    shell("settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
    for ime in shell("ime", "list", "-s").split():
        shell("ime", "disable", ime)
    print("enabled input methods after disable:", shell("ime", "list", "-s") or "none", flush=True)


def assert_installed():
    assert shell("pm", "path", PACKAGE).startswith("package:"), f"Missing APK: {PACKAGE}"


def tap(node):
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    assert match, "Missing screen bounds"
    left, top, right, bottom = map(int, match.groups())
    assert left < right and top < bottom, "Control is not visible"
    shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))


ADDRESS = "ci-fixture@example.invalid"


def focused(ui, name):
    return any(field.get("focused") == "true" for field in resource(ui, name))


def press_save():
    nodes = wait_until("the setup action is ready", lambda ui: any(n.get("enabled") == "true" for n in resource(ui, "saveButton")))
    button, = resource(nodes, "saveButton")
    tap(button)


def main():
    assert_installed()
    hide_soft_keyboard()
    launcher()
    # On a phone model it does not know (the emulator), the app first offers to set up the
    # soft keys; skip that, as a user would, to reach account setup.
    ui = wait_until("fresh account setup or the soft-key offer", lambda ui: (
        resource(ui, "email") and resource(ui, "password")) or
        any(node.get("text") == "Skip" for node in resource(ui, "button2")))
    skip = [node for node in resource(ui, "button2") if node.get("text") == "Skip"]
    if skip:
        tap(skip[0])
    ui = wait_until("provider or basic setup", lambda ui: resource(ui, "setupProviderList") or
                    (resource(ui, "email") and resource(ui, "password")))
    if resource(ui, "setupProviderList"):
        press_save()  # explicit Next from the provider selector
    wait_until("fresh account setup", lambda ui: resource(ui, "email") and resource(ui, "password"))
    press_save()
    wait_until("local validation focusing the empty email field", lambda ui: focused(ui, "email"))
    shell("input", "text", ADDRESS)
    wait_until("the synthetic address in setup", lambda ui: any(
        node.get("text") == ADDRESS for node in resource(ui, "email")
    ))
    press_save()
    wait_until("local validation focusing the empty password field", lambda ui: focused(ui, "password"))
    # No password or usable account was entered; validation never contacts a server.
    print(f"PASS: installed {PACKAGE}, opened offline setup and verified required-field focus")


if __name__ == "__main__":
    main()
