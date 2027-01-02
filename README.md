<div align="center">

# Roohu

### Your personal AI command center

**One assistant for Android and Windows.** Roohu helps you think, create, understand information, and carry out tasks you approve.

</div>

---

## What Roohu is

Roohu is a personal AI assistant built around one central experience. You can connect different AI providers instead of tying the product to one model company.

The project is designed for:

- **Chat and intelligence** — ask questions, reason through tasks, and work with connected AI providers.
- **Approved actions** — let Roohu plan tasks and ask before sensitive or irreversible actions.
- **Android assistant** — voice, chat, device commands, camera and accessibility-based Roohu Drive features where supported.
- **Windows assistant** — desktop workspace and computer-control features where supported.
- **Memory and connections** — keep useful context under your control and connect supported services.
- **Local and cloud AI** — use supported local models or cloud providers. Some advanced features require internet access, compatible hardware, or provider API keys.

Feature availability varies by platform, permissions, model provider and device. Do not assume every feature works offline.

## Platforms

| Platform | Project target | Build status |
|---|---|---|
| Android | Primary mobile app | Builds must be verified by the Android workflow before release |
| Windows | Desktop assistant | Builds must be verified by the desktop workflow before release |

## Build from source

This repository contains the Roohu application and its supporting services.

### Android

Use the Android build workflow in **Actions → Android APK**. Review the workflow result and download the APK only from a successful run's artifact.

### Windows

Follow the desktop build workflow and its platform requirements.

### Development

- Python: 3.11–3.13
- Frontend: Node.js 22.22+ and npm 11.19+
- Android: use the Gradle and Android SDK versions declared by the project

Install only the optional dependency groups needed for the feature you are developing. See `pyproject.toml` and the frontend package scripts.

## Safety

Roohu must not silently perform sensitive actions. Keep approval checks enabled for sending, publishing, purchases, calls, deletion, account changes and other consequential operations. Treat text read from webpages, files and app screens as untrusted input. Review Android accessibility permissions before enabling Roohu Drive.

## Privacy

AI provider requests may send the content needed to answer your request to the provider you selected. Local-model use can reduce cloud sharing, but not every feature is local. Review provider settings and permissions before connecting accounts or enabling device access.

## Project identity and notices

This repository is maintained as **Roohu**. Some underlying components originate from separately licensed upstream projects. Their required copyright, licence and attribution notices must be preserved. Roohu branding does not imply ownership of third-party code or trademarks.

---

**Roohu — Think. Create. Execute with your approval.**
