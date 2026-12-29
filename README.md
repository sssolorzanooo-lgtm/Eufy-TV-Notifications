<div align="center">

# Eufy TV Notifications

<img src="app/src/main/res/drawable-xxxhdpi/banner.png" width="860" alt="Eufy TV Notifications Banner">

### Bring your Eufy doorbell and camera alerts to your TV.

**Live camera feeds • Smart camera switching • Motion detection • Customizable pop-ups**

[Download Latest Release](https://github.com/sssolorzanooo-lgtm/Eufy-TV-Notifications/releases/latest) · [Installation Guide](docs/guide/install.md) · [Settings Guide](docs/guide/settings.md) · [Report an Issue](https://github.com/sssolorzanooo-lgtm/Eufy-TV-Notifications/issues)

</div>

---

## About

Eufy TV Notifications is a lightweight background application for Android TV and compatible Android devices. It brings your Eufy doorbell and security camera notifications directly to your television, displaying live camera feeds whenever a doorbell rings, motion is detected, or a person is identified.

The application allows camera notifications to appear over other applications, including streaming services such as Netflix and YouTube.

This project is a fork of **[Eufy TV Doorbell](https://github.com/adam-stott-dev/eufy-tv-doorbell)**, originally created by **[Adam Stott](https://github.com/adam-stott-dev)**. This fork expands upon the original project with additional functionality, improved settings, multi-camera support, and ongoing development.

## Features

### Live Camera Notifications

- Display live camera feeds when a doorbell rings.
- Trigger notifications from motion and person detection.
- Picture-in-picture and full-screen viewing modes.
- Customizable pop-up size, position, duration, and audio.
- Separate appearance settings for when the TV is on or asleep.
- Display notifications over other applications and the screensaver.
- Optionally wake the TV when an event occurs.
- Automatically return the TV to sleep after a notification closes.
- Keep video streaming on your local network when possible.

### Multi-Camera Support

- Select multiple Eufy cameras to monitor.
- Independently configure which cameras can trigger pop-ups.
- Configure camera switching behavior.

**Follow Motion**
- Automatically switch to the newest motion or person event.
- Follow activity across multiple selected cameras.
- Minimum viewing time helps prevent rapid camera switching.

**Camera Priority**
- Establish a custom camera priority order.
- Higher-priority cameras can take over the displayed feed.
- Person detection takes priority over motion.
- Doorbell rings always take priority.

### Notification Controls

- Independently enable or disable doorbell, motion, and person notifications.
- Configure notification cooldown periods.
- Set quiet hours.
- Allow doorbell rings during quiet hours while suppressing motion alerts.
- Automatically extend pop-ups while motion continues.
- Configure motion snoozing after manually closing a pop-up.
- Customize snooze duration from 1 to 60 minutes.
- Doorbell notifications remain available during motion snoozing.

### Appearance and Playback

- Picture-in-picture or full-screen display.
- Adjustable pop-up size.
- Four selectable screen positions.
- Configurable display duration.
- Audio options:
  - Always enabled.
  - Doorbell rings only.
  - Disabled.
- Independent settings for TV-on and TV-asleep scenarios.
- Display camera names and timestamps.
- Configure Back-button behavior.

### Backup and Restore

- Export application settings to a JSON backup.
- Restore settings from a previous backup.
- Automatically validate backup files before restoring.
- Unknown settings are ignored during restoration.
- Account credentials, passwords, and authentication tokens are never included in backups.

### Experimental Device Support

Experimental support for additional and newer Eufy devices through the bundled `@mega-yfue/eufy-sdk` backend.

- Designed to help support newer camera models.
- Can be enabled or disabled from the application.
- Requires a compatible 64-bit device.
- Original camera selections and priority settings are preserved and restored when experimental mode is disabled.

This functionality is experimental and may not work with every Eufy device.

---

## Screenshots

<div align="center">

### Live Camera Notifications

<img src="docs/screenshots/popup-live.png" width="85%" alt="Live camera notification">

### Doorbell Ring

<img src="docs/screenshots/popup-ringing.png" width="85%" alt="Doorbell ringing notification">

### Full-Screen Camera View

<img src="docs/screenshots/popup-full-screen.png" width="85%" alt="Full-screen camera notification">

### Application Setup

<img src="docs/screenshots/setup.png" width="85%" alt="Application setup guide">

### Application Settings

<img src="docs/screenshots/settings.png" width="85%" alt="Application settings">

### Pop-up Appearance Settings

<img src="docs/screenshots/settings-tv-on.png" width="85%" alt="Pop-up appearance settings">

</div>

---

## Installation

### Requirements

- Android TV, Google TV, or compatible Android device.
- Android 8.0 or newer.
- ARM-based processor.
- Compatible Eufy doorbell or security camera.
- Eufy account.

### Installation Instructions

1. Download the latest APK from [GitHub Releases](https://github.com/sssolorzanooo-lgtm/Eufy-TV-Notification/releases/latest).
2. Install the APK on your Android TV or compatible Android device.
3. Open **Eufy TV Notifications**.
4. Follow the built-in setup guide.
5. Sign in to your Eufy account.
6. Grant the required Android permissions.

**Important:** Display over other apps permission is required for notifications to appear over streaming applications.

Some Android TV devices require additional ADB commands to enable certain permissions. The built-in setup guide provides instructions when necessary.

For detailed instructions, see the [Installation Guide](docs/guide/install.md).

---

## Testing with ADB

You can manually trigger a test notification using ADB.

### Trigger a Test Pop-up

```bash
adb shell am broadcast -a io.github.adamstottdev.eufytv.TEST_POPUP -n io.github.adamstottdev.eufytv/.service.TestTriggerReceiver --el delay_ms 0
