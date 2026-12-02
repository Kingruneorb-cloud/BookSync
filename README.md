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
2. Only if you chose the PC: install Python 3.12 there, and run `start-worker.bat` from the
   download's `pc` folder.
3. Install `BookSync.apk` on the phone.
4. In the app, open **Get from PC** and type in the server's address and pairing code.

**Android app only**

1. Open the [BookSync.apk](https://github.com/Kingruneorb-cloud/BookSync/raw/android-app/BookSync.apk)
   link on the phone and install the file. Installing over an older version keeps your books.

## Your books

You bring your own: ebooks as EPUB or TXT, audiobooks as m4b, m4a, mp3, aac, ogg, opus, flac or
wav, without copy protection. Everything stays on your own devices. There is no account and no
cloud service.
