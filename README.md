<p align="center">
  <img width="120" src="app/src/main/res/mipmap/ic_launcher.png" />
  <h1 align="center">EteSync - Secure Data Sync</h1>
</p>

Secure, end-to-end encrypted, and privacy respecting sync for your contacts, calendars and tasks (Android client).

[<img src="https://play.google.com/intl/en_us/badges/images/generic/en_badge_web_generic.png"
      alt="Get it on Google Play" 
      height="80" />](https://play.google.com/store/apps/details?id=com.etesync.syncadapter)
[<img src="https://www.etesync.com/static/img/fdroid-badge.fe865d4c8f63.png"
      alt="Get it on F-Droid"
      height="80" />](https://f-droid.org/app/com.etesync.syncadapter)

![GitHub tag](https://img.shields.io/github/tag/etesync/android.svg)
[![Chat with us](https://img.shields.io/badge/chat-IRC%20|%20Matrix%20|%20Web-blue.svg)](https://www.etebase.com/community-chat/)

# Overview

Please see the [EteSync website](https://www.etesync.com) for more information.

EteSync is licensed under the [GPLv3 License](LICENSE).

# Building

EteSync uses `git-submodules`, so cloning the code requires slightly different commands.

1. Clone the repo: `git clone --recurse-submodules https://github.com/etesync/android etesync-android`
2. Change to the directory `cd etesync-android`
3. Open with Android studio or build with gradle:
  1. Android studio (easier): `android-studio .`
  2. Gradle: `./gradlew assembleDebug`
  
To update the code to the latest version, run: `git pull --rebase --recurse-submodules`

# Translating

Translators are highly welcome! 
To help with translation please go to [our Weblate page](https://hosted.weblate.org/projects/etesync/) and translate it from there.


Third Party Code
================

EteSync's source code was originally based on [DAVdroid](https://www.davx5.com) (now DAVx⁵), but the codebases have since diverged quite significantly.

EteSync uses [synctools](https://github.com/bitfireAT/davx5-ose/tree/main/synctools) from [DAVx⁵](https://github.com/bitfireAT/davx5-ose) (GPLv3) to read and write contacts, calendars and tasks in the Android content providers, and [cert4android](https://github.com/bitfireAT/cert4android) (MPL 2.0) for custom certificate management. Both are included as git submodules.

This project relies on many great third party libraries. Please take a look at the
app's about screen for more information about them and their licenses.
