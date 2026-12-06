# BookSync: Linux server + Android (a Windows PC is optional)

Read an ebook and listen to its audiobook as one book. The text follows the narrator, and the
narrator picks up from wherever you stopped reading.

Version {{VERSION}}. An always-on Linux machine keeps your library and talks to the phone.

Before a book's text and audio can be linked, a computer has to listen to the audiobook once and
work out when every word is spoken ("transcribing"). You choose which machine does that:

| | **A. The server does everything** | **B. A Windows PC helps** |
| --- | --- | --- |
| Machines | Linux server + phone | Linux server + Windows PC + phone |
| Who transcribes | The server itself | The PC, whenever it is switched on |
| Choose it when | The server has a strong processor or an NVIDIA graphics card | The server is small or must stay quiet, and you have a PC with a graphics card |
| What you install | Parts 1 and 3 below | Parts 1, 2 and 3 below |

You can switch between A and B later with one command (see [Switching](#switching-between-a-and-b)).

If you have no Linux machine at all, use the
[PC + Android download](https://github.com/Kingruneorb-cloud/BookSync/tree/pc-android) instead.
The Android app is the same file in both.

## What is in this download

| Folder or file | Goes on | What it is |
| --- | --- | --- |
| `server/` | The Linux machine | The server program and its install script, `install.sh` |
| `pc/` | The Windows PC (setup B only) | The transcribing helper and its launcher, `start-worker.bat` |
| `BookSync.apk` | The Android phone | The app |
| `sample/` | Anywhere | A two-minute test book: an ebook and its audio |
| `LICENSE`, `THIRD-PARTY.md` | | The MIT licence, and the software BookSync is built on |

## What you need

**For the server**

- Debian 12 or newer, or Ubuntu 22.04 or newer, with systemd. Other distributions are not
  supported by the install script.
- Root access (`sudo`).
- An internet connection during the install.
- Free disk space, on top of your books: about 200 MB for setup B; about 1 GB for setup A on the
  processor; about 4.5 GB for setup A with an NVIDIA graphics card.
- For an NVIDIA card to be used, its driver must already be installed, so that the command
  `nvidia-smi` shows the card. The install script does not install drivers.

**For the Windows PC (setup B only)**

- Windows 10 or 11 and about 6 GB of free disk space.
- Python 3.12, which Part 2 installs.
- An NVIDIA graphics card is strongly recommended. Without one the PC is no faster than the
  server would be.

**For the phone**

- Android 8 or newer, on the same home network as the server while books are sent or downloaded.

**Your own books**

- Ebooks as EPUB or TXT. Audiobooks as m4b, m4a, mp3, aac, ogg, opus, flac or wav.
- Copy-protected files (Kindle, Audible `.aax`) will not open.

## Part 1. Install the server

Do this on the Linux machine, in a terminal (or over SSH).

1. Install git, which fetches the download:

   ```sh
   sudo apt update
   sudo apt install -y git
   ```

2. Fetch this download:

   ```sh
   git clone --depth 1 -b linux-pc-android https://github.com/Kingruneorb-cloud/BookSync
   cd BookSync
   ```

3. Run the install script:

   ```sh
   sudo sh server/install.sh
   ```

4. It asks one question: which machine should transcribe. Type `2` for setup A (this server), or
   `1` for setup B (a Windows PC), and press Enter. Enter alone means `1`.

   To skip the question, name the setup on the command line instead:
   `sudo sh server/install.sh --no-pc` for A, or `sudo sh server/install.sh --with-pc` for B.

5. Wait for it to finish. Setup B takes about a minute. Setup A takes a few minutes, because it
   downloads the speech recognition packages (and the NVIDIA libraries if it finds a card).

6. Write down the two things it prints at the end. You need both in the next parts:

   ```
   BookSync is at:   http://192.168.1.50:8765
   Pairing code:     ABCD2345
   ```

7. If the server runs a firewall, allow port 8765 from your home network. With `ufw`:

   ```sh
   sudo ufw allow from 192.168.1.0/24 to any port 8765 proto tcp
   ```

   (Put your own network in place of `192.168.1.0/24`.)

8. Check it from another computer at home: open the address from step 6 in a browser. BookSync's
   library page appears and asks for the pairing code.

**What the script did.** It installed BookSync into `/opt/booksync`, added a service account
named `booksync`, and set it up as a systemd service called `booksync` that starts by itself after
a restart. Besides that it only installed Debian's `python3-venv` package. Nothing else on the
machine is changed.

**With setup A you are done with the computers: skip to Part 3.**

## Part 2. Install the helper on the Windows PC (setup B only)

1. **Install Python.** Download "Windows installer (64-bit)" for Python 3.12 from
   <https://www.python.org/downloads/windows/> and run it. On its first screen tick
   **Add python.exe to PATH**, then click **Install Now**.
   (Or, in a Command Prompt: `winget install Python.Python.3.12`.)
2. **Get the `pc` folder.** Download
   [this package as a ZIP](https://github.com/Kingruneorb-cloud/BookSync/archive/refs/heads/linux-pc-android.zip),
   unzip it, and move the `pc` folder somewhere it can stay, for example `Documents\BookSync`.
3. **Tell it where the server is.** Double-click **`start-worker.bat`** in that folder. Windows
   may warn that the file came from the internet: choose **Run**, or **More info** and then
   **Run anyway**. The first time, it opens a file called `worker.json` in Notepad. Replace the
   example address and code
   with the two things the server printed in Part 1, so that it looks like this:

   ```json
   {
     "server": "http://192.168.1.50:8765",
     "code": "ABCD2345"
   }
   ```

   Save, close Notepad, and press a key in the black window to close it.
4. **Start it.** Double-click `start-worker.bat` again. The first run downloads about 1.5 GB of
   packages into that folder and takes 5 to 15 minutes. Nothing is installed outside the folder.
   Later starts take a few seconds.
5. It is working when the window says `BookSync worker: watching http://...`. Leave the window
   open whenever you want books synced, and close it to stop.

The PC does not have to be on all the time. Books added while it is off wait on the server, and
can be read and listened to in the meantime. Only the link between text and audio waits. With
nothing to do for five minutes, the helper gives the graphics card's memory back.

## Part 3. Install the app on the phone

1. On the phone, open this link in a browser and download the file:
   <https://github.com/Kingruneorb-cloud/BookSync/raw/android-app/BookSync.apk>
   (or copy `BookSync.apk` from this download to the phone).
2. Open the downloaded file. Android asks once whether your browser or file manager may install
   apps. Tap **Settings**, turn on **Allow from this source**, go back, and tap **Install**.
3. Google Play Protect may say it does not recognise the app. That is expected for an app from
   outside the Play Store. Choose **Install anyway**.
4. Open BookSync and tap **Files on this phone**, then **Open the setting**. Turn on the switch
   Android shows (**Allow access to manage all files**) and go back. BookSync needs this to find
   and play the ebooks and audiobooks already stored on the phone. If all your books will come
   from the server, you can skip this step.
5. Open **Get from PC**, type in the server's address and pairing code from Part 1, and tap
   **Connect**. This is done once; the phone remembers the server.

## Part 4. Add your first book

Try the test book first, to see the whole chain work:

1. The test book has to be on the computer whose browser you use, not on the server. On any
   computer at home, download
   [this package as a ZIP](https://github.com/Kingruneorb-cloud/BookSync/archive/refs/heads/linux-pc-android.zip)
   and unzip it; the `sample` folder is inside. (Skip this if you already did it in Part 2.)
2. On that computer, open the server's address in a browser and enter the pairing code.
3. Find **Add a book**. Under **Ebook**, choose `the-western-sea.epub` from the `sample` folder.
   Under **…or an audiobook folder**, choose the `audio` folder next to it. If the browser asks
   whether to upload the folder's files, say yes. Click **Import**.
4. The book appears at once and says it is waiting or being transcribed. With setup A the server
   starts straight away. With setup B it starts when the PC's helper is running. The very first
   book also downloads the speech model (about 0.5 GB on a processor, 1.6 GB on a graphics card),
   so allow a few minutes.
5. When the book says **Synced**, open **Get from PC** on the phone and tap **Download to phone**
   next to it.
6. Open the book on the phone and press Play. The spoken word is highlighted as it goes.

Your real books can be added in three ways:

- **From a browser**, as above.
- **From the phone.** Tap **Add a book**, or open **Files on this phone**. You can read or listen
  straight away. When a book has both its ebook and its audio, the phone sends it to the server
  to be synced, and the result comes back by itself.
- **From folders on the server.** If your ebooks and audiobooks are already filed on the server,
  tell BookSync where they are: open `/opt/booksync/booksync.env` in an editor
  (`sudo nano /opt/booksync/booksync.env`), remove the `#` in front of `BOOKSYNC_SHELF_BOOKS` and
  `BOOKSYNC_SHELF_AUDIO`, put in your two folders, save, and run
  `sudo systemctl restart booksync`. Every two minutes the server looks through them; an ebook and
  an audiobook with the same title become one book. Nothing in those folders is changed, moved or
  deleted. The `booksync` account must be able to read them. The phone downloads such books by
  itself while the app is open on Wi-Fi.

An ebook alone or an audiobook alone is fine too. Add the other half later and the book is
completed.

## How long transcribing takes

- **On an NVIDIA graphics card** (server or PC): roughly 10 to 20 minutes for a 10-hour audiobook
  on a recent card, with the most accurate model.
- **On a processor**: a smaller model is used. A recent desktop processor works through audio
  many times faster than it plays, so a 10-hour book takes on the order of an hour; older or
  low-power processors take several times longer. The book can be read and listened to while it
  waits.

With setup A, two lines in `/opt/booksync/booksync.env` change this: `BOOKSYNC_MODEL` picks the
speech model (for example `small`, `medium` or `large-v3-turbo`; bigger is more accurate and
slower), and `BOOKSYNC_THREADS` sets how many processor threads it may use (four if left alone).
Run `sudo systemctl restart booksync` after changing them.

## Switching between A and B

Run the install script again from the download folder with the other option. The library, the
pairing code and your settings are kept.

```sh
sudo sh server/install.sh --no-pc     # the server transcribes by itself from now on
sudo sh server/install.sh --with-pc   # a Windows PC does it from now on
```

## Using the app

- **Starting.** BookSync opens on the book you were last reading. Go back to see the shelf. A
  tick box at the bottom of the library turns this off.
- **Reading.** Tap the left or right side of the page, or swipe. Tap the middle for the controls:
  contents, search, text size, the page slider and the player. If the page jumps a long way from
  where you were, the place you left is kept under Contents › Places.
- **Listening.** Press Play. The word being spoken is highlighted and the pages turn by
  themselves. Double-tap a word and the narrator jumps to it. Read ahead, then press Play: the
  narrator starts from the top of the page you are on. If you turn pages while it plays, the page
  waits for the narrator and then follows again; **Back to the narrator** returns at once.
- **Sleep timer.** Tap the moon at the right of the player controls and choose 15, 30, 45 or 60
  minutes. The narrator pauses after that much listening, with the screen on or off.
- **Android Auto.** BookSync has its own icon in the car, with your books and the chapters of the
  one that is playing. Android Auto hides apps from outside the Play Store until you allow them:
  on the phone open Settings › Connected devices › Android Auto, tap **Version** at the bottom,
  then tap **Version and permission info** ten times, open the ⋮ menu › Developer settings, and
  tick **Unknown sources**. Reconnect the phone to the car.

## Updating

- **The app, by itself (from version 1.6.7).** The server hands the `BookSync.apk` that came in
  its download to the phone. When that file is newer than the app on the phone, the phone fetches
  it the next time it reaches the server. The first time, the shelf shows **Update now**: tap it,
  and Android asks once to let BookSync install it (**Settings**, **Allow from this source**, then
  **Update**); open BookSync again afterwards. From then on a newer version installs by itself
  when you leave the app and nothing is playing. On Android 11 and older, tap **Update now** each
  time. So updating the server, below, updates the phone too. To switch this off, untick
  **Keep this app up to date** at the bottom of the app's library screen.
- **The app, by hand.** Download the newest `BookSync.apk` (the link in Part 3 always has it) and
  install it over the old one. Books and reading positions are kept.
- **The server.** Delete the `BookSync` folder you fetched in Part 1 (`rm -rf BookSync`; this is
  only the download, not your library), then repeat steps 2 and 3 of Part 1. The script keeps
  your setup (A or B), the library, the pairing code and your settings.
- **The PC (setup B).** Download the ZIP again and replace the `app` folder inside your `pc`
  folder with the new one. Keep `worker.json` and `.venv`.

## If something goes wrong

| Problem | What to do |
| --- | --- |
| The phone or the PC cannot reach the server | Check that they are on the same network as the server (not a guest network) and that port 8765 is open on it. On the server, `sudo systemctl status booksync` shows whether it is running, and `sudo journalctl -u booksync -n 50` shows why not. |
| You lost the pairing code | `sudo cat /opt/booksync/library/pairing-code.txt` on the server. |
| A book says "Waiting for your PC to transcribe this" | Setup B: the helper is not running; start `start-worker.bat` on the PC. No PC? Switch to setup A (see above). |
| The helper says the pairing code was rejected | The code in `worker.json` does not match the server's. Correct it and start the helper again. |
| The helper says the server transcribes by itself | The server is on setup A, so the PC is not needed. To use the PC, run `sudo sh server/install.sh --with-pc` on the server. |
| `start-worker.bat` says Python is missing | Do step 1 of Part 2, making sure "Add python.exe to PATH" is ticked, and run it again. |
| The install script says "This needs root" | Run it with `sudo` in front, as shown in Part 1. |
| An NVIDIA card in the server is not used | `nvidia-smi` must work on the server before you run the install script. Install NVIDIA's driver, then run `sudo sh server/install.sh --no-pc` again. |
| Transcribing is very slow | It is running on a processor. Use a machine with an NVIDIA graphics card for it (setup B, or a card in the server), or leave it running. |
| You want a new pairing code | `sudo rm /opt/booksync/library/pairing-code.txt` and `sudo systemctl restart booksync`. Then put the new code in `worker.json` and reconnect the phone. |

## Good to know

- Everything stays on your own machines. There is no account and no cloud service.
- The internet is used for three things: the downloads during install, the speech model, and
  looking up titles, covers and series (Open Library and Wikidata, which are sent only a title and
  author). The last one has an off switch at the bottom of the phone's library.
- Do not forward port 8765 from your router to the internet. The pairing code is the only thing
  protecting the server.
- To remove the server: `sudo systemctl disable --now booksync`, then
  `sudo rm /etc/systemd/system/booksync.service` and `sudo rm -r /opt/booksync` (that folder holds
  the library).
