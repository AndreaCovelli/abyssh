# Privacy policy

Abyssh has no telemetry. It has no analytics, crash reporting, advertising, or accounts,
and the app itself sends nothing to its developer or to any other third party.

## Network connections

Abyssh connects only to the hosts you choose, using SSH or Tailscale SSH. Links you tap
in a terminal, and files you open from the file browser, go to another app on your phone.

The hosts you connect to see what any SSH server sees, such as your IP address and
username. Downloading Abyssh from GitHub Releases is subject to GitHub's own privacy
policy.

## Data on your device

Everything Abyssh stores stays on your device:

- Host profiles, including groups, favourites, and when you last connected to each host.
- Passwords, key passphrases, and private keys, which are encrypted with a key that the
  Android Keystore protects.
- The host keys you've trusted, and your settings.
- Files you open from a server, which are cached until the next time Abyssh starts, or
  until Android clears the app's cache.
- The local shell's home directory, with anything you or its programs save there.
- Static terminal images from verified tmux sessions, encrypted with a key protected
  by Android Keystore so images can reappear after an app restart. Closing a tab
  keeps its images. Abyssh removes inactive images after seven days, or sooner
  when you delete the host, tmux confirms a session has ended, or the cache fills up.
  If Abyssh cannot verify which session deleted an image, it may clear cached
  images for other windows on the same host.

Android's own backup and device transfer leave all of this out. Your hosts and keys leave
the device only when you export an encrypted backup yourself, and that file goes wherever
you save it. The backup leaves out your settings, the local shell's files,
terminal images, the host keys you've trusted, and when you last connected.

Uninstalling Abyssh or clearing its storage deletes all of this.

## Permissions

| Permission | Why Abyssh asks for it |
| --- | --- |
| Internet and network state | To connect to your hosts, and to reconnect when the network changes |
| Local network | To reach hosts on your local network |
| Foreground service | To keep sessions connected while the app is in the background |
| Notifications | To show that sessions are running, and to show notifications a program in the terminal asks for (OSC 9/777/99) as soon as they arrive. When a program asks to hear about its notification, Abyssh tells it, on the host it runs on, that you tapped the notification or that it closed |
| Biometrics and fingerprint | To verify it's you for the app lock, before connecting, and for backups |

Abyssh reads files only through the system file picker, which gives it the files you
choose and nothing else.

## Changes

Changes to this policy are made in this file, so its
[history](https://github.com/AndreaCovelli/abyssh/commits/main/PRIVACY.md) shows every
version. Questions are welcome in the
[issue tracker](https://github.com/AndreaCovelli/abyssh/issues).
