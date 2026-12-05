# Third-party software

BookSync itself is under the MIT License (see `LICENSE`). It is built on the software below,
which stays under its own licences.

## Inside BookSync.apk

These libraries are compiled into the Android app.

| Library | Licence |
| --- | --- |
| [AndroidX Media3](https://github.com/androidx/media) (ExoPlayer, Session, Extractor) | Apache-2.0 |
| [AndroidX WebKit, Core KTX and Car App](https://developer.android.com/jetpack/androidx) | Apache-2.0 |
| [Kotlin standard library](https://github.com/JetBrains/kotlin) | Apache-2.0 |
| [jsoup](https://jsoup.org/) | MIT |

The Apache License 2.0 is at <https://www.apache.org/licenses/LICENSE-2.0>.

## Installed on the computer

These are not part of the downloads. `start.bat`, `start-worker.bat` and `server/install.sh`
have `pip` fetch them from the Python Package Index on first run.

| Package | Licence |
| --- | --- |
| [FastAPI](https://github.com/fastapi/fastapi) | MIT |
| [Uvicorn](https://github.com/encode/uvicorn) | BSD-3-Clause |
| [python-multipart](https://github.com/Kludex/python-multipart) | Apache-2.0 |
| [Beautiful Soup](https://www.crummy.com/software/BeautifulSoup/) | MIT |
| [PyAV](https://github.com/PyAV-Org/PyAV) | BSD-3-Clause; its packages carry FFmpeg libraries under FFmpeg's own licences |
| [faster-whisper](https://github.com/SYSTRAN/faster-whisper) and [CTranslate2](https://github.com/OpenNMT/CTranslate2) | MIT |

They bring further packages of their own; `pip show <name>` on the computer names each one's
licence.

## Downloaded on first use

- **Whisper speech models** ([OpenAI Whisper](https://github.com/openai/whisper), MIT), in the
  CTranslate2 form published for faster-whisper. The computer that transcribes downloads one
  from Hugging Face the first time it is needed.

## Optional, not open source

- **NVIDIA cuBLAS and cuDNN** (`nvidia-cublas-cu12`, `nvidia-cudnn-cu12`), under NVIDIA's own
  licence. They are only used to transcribe on an NVIDIA graphics card. BookSync works without
  them, on the processor. On Windows, delete their two lines from `requirements.txt` before the
  first run to leave them out. On Linux the installer adds them only when the server transcribes
  and it finds a working NVIDIA card.
