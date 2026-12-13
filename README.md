# Scout Drop app (integration in progress)

Framework-only Android app for the Scout Drop daemon. Build the debug APK with `./build.sh` using a local JDK and Android SDK (`ANDROID_SDK_ROOT` or `~/Android/Sdk`). The job directory receives `out/ScoutDrop.apk` and a local debug signing key. Neither belongs in the public repository. `Android.bp` provides a platform-signed system_ext priv-app module.

The socket protocol and staging interface are still being integrated with the daemon. The developer screen (tap the version seven times) can select the existing rooted-phone `owly_ctl.sh` fallback. The debug build is not signed with the ROM key and cannot update a differently signed system app. This is experimental and not release-ready.

## Transfer regression checks

Run `./tests/run-host-tests.sh` with a JDK for the host cancellation and radio-queue checks. The host tests do not exercise the Scout daemon, Bluetooth or AirDrop.

On a phone running the matching ROM and daemon, use Android Share → AirDrop with a local file, a cloud-backed file and an HTTP link. Check that:

- Cancel during discovery-to-send preparation or while a cloud-backed file is still opening produces no offer on the receiving device.
- Cancel and immediately retry to a different device: the old notification must not cancel the retry, and only the second device should see an offer.
- Both normal delivery and active-transfer cancellation work; repeat with timed receiving enabled and verify the phone remains visible.
- With Bluetooth off, declining the prompt leaves receiving off; accepting starts the timer. Test Stop, timer expiry and exact-alarm denial.
- A long device list scrolls, and separate share windows do not pick up each other's result.
