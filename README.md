# BookSync: PC + Android

Read an ebook and listen to its audiobook as one book. The text follows the narrator, and the
narrator picks up from wherever you stopped reading.

Version 1.6.3. A Windows PC and an Android phone are all it uses. The PC keeps your library
and links each book's text to its audio; the phone then holds the finished book and works without
the PC, including in the car.

**[Download this package as a ZIP](https://github.com/Kingruneorb-cloud/BookSync/archive/refs/heads/pc-android.zip)**

## What is in this download

| File | What it is |
| --- | --- |
| `Start here.html` | The full guide. Open it in any browser. |
| `start.bat` | Starts BookSync on the PC. It sets itself up the first time. |
| `BookSync.apk` | The Android app |
| `app/`, `requirements.txt` | The PC program and the list of packages it needs |
| `sample/` | A two-minute test book: an ebook and its audio |

## What you need

- **A Windows 10 or 11 PC** with about 6 GB of free disk space and an internet connection for the
  first run. An NVIDIA graphics card makes syncing fast (10 to 20 minutes for a 10-hour book on a
  recent card). Without one it still works, with a smaller speech model, and a long book can take
  hours.
- **Python 3.12** on the PC. Step 1 below installs it.
- **An Android phone**, Android 8 or newer, on the same Wi-Fi as the PC while books are being
  synced or downloaded.
- **Your own books.** Ebooks as EPUB or TXT. Audiobooks as m4b, m4a, mp3, aac, ogg, opus, flac or
  wav. Copy-protected files (Kindle, Audible `.aax`) will not open.

## Installing

### 1. Install Python on the PC

1. Open <https://www.python.org/downloads/windows/> and download the
   "Windows installer (64-bit)" for Python 3.12.
2. Run it. On its first screen tick **Add python.exe to PATH**, then click **Install Now**.

(Or, in a Command Prompt: `winget install Python.Python.3.12`.)

### 2. Install BookSync on the PC

1. Download the ZIP with the link at the top of this page.
2. Unzip it somewhere it can stay, for example `Documents\BookSync`. Your library will be kept
   inside this folder.
3. Double-click **`start.bat`**. The first run downloads about 1.5 GB of packages into the folder
   and takes 5 to 15 minutes. Nothing is installed outside the folder. Later starts take a few
   seconds.
4. Windows asks whether Python may use the network. Allow it on **private** networks. The
   phone cannot reach the PC otherwise.
5. Your browser opens BookSync's library page, `http://127.0.0.1:8765`. Leave the black window
   open while you use BookSync; closing it stops BookSync.

### 3. Install the app on the phone

1. Copy `BookSync.apk` from the folder to the phone (USB cable, email or a cloud drive), or open
   this link in the phone's browser:
   <https://github.com/Kingruneorb-cloud/BookSync/raw/android-app/BookSync.apk>
2. Open the file on the phone. Android asks once whether that app may install other apps. Allow
   it, then tap **Install**.
3. Google Play Protect may say it does not recognise the app. That is expected for an app from
   outside the Play Store. Choose **Install anyway**.
4. Open BookSync. When it asks for **All files access**, turn it on. It needs this to find the
   ebooks and audiobooks already on the phone.

### 4. Connect the phone to the PC

1. On the PC, scroll to the bottom of the library page. Under **Phone app** it shows the PC's
   address (something like `http://192.168.1.20:8765`) and a pairing code.
2. On the phone, open **Get from PC**, type both in, and tap **Connect**.

This is done once. The phone remembers the PC.

### 5. Add your first book

Try the test book first:

1. On the PC's library page, under **Add a book**, pick `the-western-sea.epub` from the `sample`
   folder as the ebook, and the `audio` folder next to it as the audiobook.
2. Click **Import**. The book appears at once and is synced in the background. The very first
   book also downloads the speech model (1.6 GB with an NVIDIA card, about 0.5 GB without).
3. When it says **Synced**, open **Get from PC** on the phone and download it.

Add your real books the same way, or straight from the phone with **Add a book**: the phone sends
a book that has both its ebook and its audio to the PC to be synced, and the result comes back by
itself.

## Using it

`Start here.html` explains reading, listening, Android Auto, and what to do if something goes
wrong.

## Updating

- **The app.** Install the newest `BookSync.apk` over the old one. Books and reading positions
  are kept.
- **The PC program.** Download the ZIP again and copy its `app` folder, `start.bat` and
  `requirements.txt` over the old ones. Keep your `library` and `.venv` folders.

## Other downloads

- Have an always-on Linux machine? See
  [Linux server + Android](https://github.com/Kingruneorb-cloud/BookSync/tree/linux-pc-android).
- Only want the newest app? It is always at
  <https://github.com/Kingruneorb-cloud/BookSync/raw/android-app/BookSync.apk>. The app is the same
  file in every download.
