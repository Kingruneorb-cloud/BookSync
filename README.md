# BookSync

Uses separate ebook and audiobook files to provide a synced listening/reading experience through one app.

Read an ebook and listen to its audiobook as one book. The text follows the narrator, and the
narrator picks up from wherever you stopped reading. It works offline on the phone and in the car
with Android Auto.

## Downloads

Each download is its own branch. Pick the one that matches what you have.

| You have | Get this | Download |
| --- | --- | --- |
| A Windows PC and an Android phone | [PC + Android](https://github.com/Kingruneorb-cloud/BookSync/tree/pc-android) | [ZIP](https://github.com/Kingruneorb-cloud/BookSync/archive/refs/heads/pc-android.zip) |
| An always-on Linux machine and an Android phone (a Windows PC can help, but is optional) | [Linux server + Android](https://github.com/Kingruneorb-cloud/BookSync/tree/linux-pc-android) | [ZIP](https://github.com/Kingruneorb-cloud/BookSync/archive/refs/heads/linux-pc-android.zip) |
| BookSync already, and only want the newest app | [Android app](https://github.com/Kingruneorb-cloud/BookSync/tree/android-app) | [BookSync.apk](https://github.com/Kingruneorb-cloud/BookSync/raw/android-app/BookSync.apk) |

The Android app is the same file in all three. It works with either setup.

BookSync is open source. The code is on this page's branch:
**[download the source as a ZIP](https://github.com/Kingruneorb-cloud/BookSync/archive/refs/heads/main.zip)**,
or see [Source code](#source-code) below.

## How it works

A computer listens to each audiobook once and works out when every word is spoken. After that the
phone holds the finished book and needs nothing else: the text follows the narrator, and you can
switch between reading and listening at any point.

## Installing, in short

Each download's own page has the full steps. This is what they come to.

**PC + Android**

1. Install [Python 3.12](https://www.python.org/downloads/windows/) on the PC, ticking
   "Add python.exe to PATH".
2. Unzip the download and double-click `start.bat`. The first run sets itself up (about 1.5 GB,
   5 to 15 minutes).
3. Install `BookSync.apk` on the phone.
4. In the app, open **Get from PC** and type in the address and pairing code shown at the bottom
   of the PC's library page.

**Linux server + Android**

1. On the Linux machine (Debian 12 or Ubuntu 22.04, or newer):

   ```sh
   sudo apt update && sudo apt install -y git
   git clone --depth 1 -b linux-pc-android https://github.com/Kingruneorb-cloud/BookSync
   cd BookSync
   sudo sh server/install.sh
   ```

   It asks whether the server should do the listening itself or leave it to a Windows PC, and
   ends by printing the server's address and pairing code.
2. Only if you chose the PC: install Python 3.12 there, run `start-worker.bat` from the
   download's `pc` folder, and type the server's address and pairing code into the file it opens.
3. Install `BookSync.apk` on the phone.
4. In the app, open **Get from PC** and type in the server's address and pairing code.

**Android app only**

1. Open the [BookSync.apk](https://github.com/Kingruneorb-cloud/BookSync/raw/android-app/BookSync.apk)
   link on the phone and install the file. Installing over an older version keeps your books.

## Your books

You bring your own: ebooks as EPUB or TXT, audiobooks as m4b, m4a, mp3, aac, ogg, opus, flac or
wav, without copy protection. Everything stays on your own devices. There is no account and no
cloud service.

## Privacy

BookSync has no accounts, no ads, no analytics and no tracking, and nothing in it asks for money.
Your books, your reading position and your highlights stay on your own devices. These are all the
connections it makes:

- **Phone to your own computer**, over your home network, when you fetch or sync a book. It uses
  the address and pairing code you typed in. Over the same connection the app can update itself
  from the `BookSync.apk` in your computer's BookSync folder; it never fetches an update from the
  internet, and it can be switched off at the bottom of the app's library screen.
- **Open Library and Wikidata**, from the phone, to find covers, titles and series. Only a book's
  title and author are sent. Switch it off at the bottom of the app's library screen: untick
  "Look up titles, covers and series online".
- **Hugging Face**, from the computer that transcribes, once, to download the speech model.
- **The Python Package Index**, from the computer, on first run, to install the packages it needs.

The app asks Android for these permissions:

| Permission | Why |
| --- | --- |
| All files access | To find the ebooks and audiobook folders already on the phone, and play audio from where it is. Optional: without it you can still get books from your computer. |
| Network | To reach your computer, and for the lookups above. |
| Notifications, foreground service, wake lock | The player notification, and playing on with the screen off. |
| Install apps | Only to update BookSync itself from the `BookSync.apk` on your own computer. Android accepts the file only if it was signed with the same key as the app you installed. Optional: untick "Keep this app up to date" in the app. |

## Source code

This branch, `main`, holds the source of everything in the downloads.

| Folder | What it is |
| --- | --- |
| `android/` | The Android app: Kotlin, with the reading screen in `app/src/main/assets/ui/` (HTML, CSS, JavaScript). |
| `app/` | The program for the computer: Python (FastAPI), with its web page in `app/static/`. `worker.py` is the helper PC's part. |
| `homeserver/` | Installer, service file and guide of the Linux server download. |
| `standalone/` | Launcher and guide of the PC download. |
| `sample/`, `tests/` | A short test book, the script that makes it, and tests. |
| `make-standalone.py`, `make-homeserver.py` | Build the two downloads from the above. |

**Building the app:** install JDK 17 and the Android SDK (platform 35), then open the `android`
folder in Android Studio, or run this in it with Gradle 8.11 or newer:

```sh
gradle assembleDebug
```

The app is then at `android/app/build/outputs/apk/debug/app-debug.apk`. A build of your own is
signed with your own key, so uninstall the downloaded app before installing it.

**Running the computer's part from source:** on Windows, install Python 3.12 and run `start.bat`.

**Building the downloads:** copy the app you built into this folder as `BookSync.apk`, then run
`python make-standalone.py` and `python make-homeserver.py`. The packages appear in `dist/`.

## Licence

BookSync is free and open-source software under the [MIT License](LICENSE). The software it is
built on is listed in [THIRD-PARTY.md](THIRD-PARTY.md).
