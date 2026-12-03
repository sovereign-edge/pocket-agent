# Pocket Agent

A private, on-device personal agent for a GrapheneOS Pixel. It does the things Hermes Agent does (memory about you, self-written skills, past-chat search, scheduled automations, sub-agents) as a native Android app. It can also read your messages, calendar and notifications, and operate other apps on screen.

It comes in two versions built from the same code:

| | **Pocket Agent** (`claude` flavor) | **Pocket Agent Free** (`free` flavor) |
|---|---|---|
| Model | Claude, through the Anthropic API or your Claude Code session | Free open-weight models: Qwen, Gemma, gpt-oss, GLM, DeepSeek, Kimi and more |
| Where the model runs | Anthropic's servers | On the phone, on your own server, or on a free/low-cost hosted API, as you choose |
| Cost | API usage or your Claude plan | Free (DeepSeek's API is optional and paid) |
| App ID | `com.sovereignedge.pocketagent` | `com.sovereignedge.pocketagent.free` |

Both can be installed side by side. Tools, memory, skills, automations, approvals and the Claude Code bridge are the same in both.

No analytics and no dependency on Google Play Services, in either version.

## Build

Requirements on the Mac: JDK 21 (`brew install openjdk@21`) and the Android SDK (platform 37.2, build-tools 36). The path is set in `local.properties`. The free version also needs NDK 29.0.14206865 and CMake 3.31.6 from the SDK manager, and the llama.cpp submodule:

```bash
git submodule update --init --depth 1
```

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ./gradlew :app:assembleClaudeDebug :app:assembleFreeDebug
```

The APKs are written to `app/build/outputs/apk/claude/debug/app-claude-debug.apk` and `app/build/outputs/apk/free/debug/app-free-debug.apk`. The first free build compiles llama.cpp for several ARM CPU levels and takes a while.

For signed, shrunk release builds, put your keystore details in `~/.gradle/gradle.properties`. Never put them in this repo.

```properties
pocketagent.storeFile=/path/to/pocketagent-release.jks
pocketagent.storePassword=...
pocketagent.keyAlias=pocketagent
pocketagent.keyPassword=...
```

```bash
./gradlew :app:assembleClaudeRelease :app:assembleFreeRelease -Pminify
```

## Pocket Agent: two ways to run it

| | Claude Code bridge | Standalone (API key) |
|---|---|---|
| Model access | Claude Code on your computer, on your **Pro or Max** plan | A Claude Console API key, billed per token |
| Where you chat | The official Claude app (Remote Control) or Claude Code itself | Pocket Agent's own chat |
| What Pocket Agent does | Provides phone tools over MCP, and asks you to approve actions | Runs the whole agent: memory, skills, automations, sub-agents |
| Needs your computer on | Yes | No |

Anthropic only allows Claude subscription logins in Claude Code and its other native apps. Third-party apps may not offer a claude.ai login, or pass requests through subscription credentials. See [Claude Code legal and compliance](https://code.claude.com/docs/en/legal-and-compliance). So Pocket Agent never asks for or stores your Claude login. In bridge mode, Claude Code is the agent and Pocket Agent is a tool server.

## Use your Claude subscription (bridge)

1. **Tailscale on both devices.** On the phone, install Tailscale from F-Droid (`com.tailscale.ipn`) and connect. On the Mac, install it with `brew install --cask tailscale`, open it and sign in to the same tailnet.
2. **Start the bridge.** In Pocket Agent, open **Settings › Claude Code bridge** and turn on **Run bridge**. It listens only on the phone's Tailscale address (100.x.y.z), port 8765, and every request needs a random 256-bit token.
3. **Connect Claude Code.** Tap **Copy command** or **Share** and run the command on the Mac. Taildrop is an easy way to move it.
   ```bash
   claude mcp add --transport http --scope user phone http://100.x.y.z:8765/mcp --header "Authorization: Bearer <token>"
   ```
   Check the connection with `claude mcp list`.
4. **Chat from the phone.** On the Mac, start `claude remote-control` in any folder. Open the Claude app on the phone, then open that session from the Code tab. Ask for things like "what did I miss in my notifications this morning?" or "text Sam I'm running late".
5. **Approve on the phone.** Anything that sends, taps, types or changes data waits for your approval on the phone. With screen control enabled, the prompt appears on top of the Claude app; otherwise it arrives as a notification. It times out and is denied after 2 minutes. "Allow 15 min" skips repeat prompts for that one tool, but never for sending SMS. These tools are also marked `anthropic/requiresUserInteraction`, so Claude Code shows its own full permission prompt as well.

There is also a USB option: choose **USB (adb forward)**, run `adb forward tcp:8765 tcp:8765`, and use `http://127.0.0.1:8765/mcp` in the command.

In bridge mode, memory, skills and scheduled tasks come from Claude Code (CLAUDE.md, skills, `/loop` and routines), not from Pocket Agent.

## Pocket Agent Free

Open **Settings › Model** and answer a few questions:
- **Privacy:** nothing leaves my phone, only my own devices, or a cloud provider is fine
- **Cost:** free only, or a few dollars a month is fine
- **Priority:** speed, balance or quality
- **Offline:** whether it must work without internet
- **Your own server:** whether you run one, and how much memory it has
- **Licenses:** whether you want OSI-approved licenses only

The app ranks every supported model and backend against those answers, shows the best matches with the reasons and trade-offs, and lets you pick any of them.

### Backends

| Backend | How it works | What leaves the phone |
|---|---|---|
| **On this phone** | llama.cpp on the CPU. Downloads a GGUF file from Hugging Face once, verified by SHA-256. | Nothing |
| **Your own server** | Any OpenAI-compatible server: Ollama, LM Studio or llama.cpp's `llama-server`, ideally reached over Tailscale. **Test connection** checks the address and model. | Prompts and tool results, to your machine |
| **Gemini API (free)** | Gemma 4 31B or 26B-A4B through Google's OpenAI-compatible endpoint. | Prompts and tool results, to Google |
| **DeepSeek API** | DeepSeek V4.1 Flash or V4 Pro. Paid, but cheap. | Prompts and tool results, to DeepSeek (stored in China) |

Google's terms ask apps not to send personal information to the Gemini API's free tier, which may be used for training and read by reviewers. So with that backend the SMS, notification, call log, screen, file and memory tools are switched off, and it works as a general assistant only.

### Models

Phone models (16 GB Pixel):

| Model | Download | License | Notes |
|---|---|---|---|
| Qwen3.5 4B | 2.6 GB | Apache-2.0 | Fast, good tool calling for its size |
| Qwen3.5 9B | 5.4 GB | Apache-2.0 | Strongest tool caller that fits on a phone |
| Gemma 4 E2B | 3.3 GB | Apache-2.0 | Fastest |
| Gemma 4 E4B | 5.2 GB | Apache-2.0 | |
| Gemma 4 12B | 7.0 GB | Apache-2.0 | Only just fits |

Server models, by memory: Phi-4 mini and gpt-oss 20B (16 GB), Gemma 4 26B-A4B, Qwen3.8 27B, Gemma 4 31B and Qwen3.6 35B-A3B (24–32 GB), gpt-oss 120B (72 GB), DeepSeek V4 Flash and GLM-5.3 Flash (180–192 GB), MiniMax M3 (256 GB), and GLM-5.3, DeepSeek V4.1 Flash, DeepSeek V4 Pro and Kimi K3 on multi-GPU servers. Each shows its `ollama pull` tag or Hugging Face repo. Models under conditional licenses (MiniMax, GLM-5.3, Kimi K3) are labeled, and the "OSI-approved only" preference hides them.

The full list, with sizes, checksums, sampling settings and benchmark notes, is in `app/src/free/java/dev/pocketagent/free/Catalog.kt`.

### On-device engine

- **Build:** llama.cpp release `b10948`, as a git submodule in `llama/src/main/cpp/llama.cpp`, built for arm64 with one library per CPU feature level. The best level is picked at runtime.
- **Prompts and tool calls:** prompts use each model's own chat template, including tools. Tool calls are constrained by the template's grammar and parsed by llama.cpp's chat parser, the same code `llama-server` uses.
- **Cache reuse:** the prompt cache is reused across tool steps. Qwen3.5's hybrid layers can't rewind, so the engine snapshots the cache after each prompt instead.
- **Thinking:** off by default on the phone. It's slow, and Qwen3.5 9B sometimes writes tool calls inside its reasoning.

## Install on GrapheneOS

1. Copy an APK to the phone and open it. GrapheneOS will ask you to allow installs from that source, once. Or use `adb install` with USB debugging turned on.
2. **Pocket Agent:** go to **Settings** and paste your Anthropic API key. **Pocket Agent Free:** go to **Settings › Model**, pick a model and set it up. Any keys are encrypted with a Keystore key, backed by StrongBox / Titan M2 when available.
3. Tap **Grant missing permissions**. Where GrapheneOS offers Contact Scopes or Storage Scopes, you can grant those instead of full access.
4. For screen control and notification reading:
   1. Open **App info › ⋮ › Allow restricted settings**. GrapheneOS blocks both of these for sideloaded apps until you do.
   2. Turn on the accessibility service.
   3. Turn on notification access.
5. For automations, allow **Alarms & reminders** so runs happen on time.
6. Optional: set the app as the **default digital assistant**, so long-press power opens it listening.
7. Optional, for voice: install a speech recognizer and a text-to-speech engine, such as RHVoice or SherpaTTS. GrapheneOS ships neither. On-device recognition is used when one is available.

Keep the app's **Network** permission on (the GrapheneOS per-app toggle). A Pocket Agent Free install that only uses an on-device model can turn it off after the model has downloaded.

## What it can do

| Area | Tools | Approval |
|---|---|---|
| Personal data | search contacts, list/send SMS, list/create calendar events, call log, recent notifications | Reading runs without asking. Sending an SMS asks **every** time. Creating an event asks. |
| Files | list/read/write in `Android/data/<application id>/files/workspace` (`com.sovereignedge.pocketagent`; Free adds `.free`, debug builds add `.debug`) | Writes ask |
| Web | Pocket Agent: Anthropic web search and web fetch (these run on Anthropic's servers). Free: `fetch_url`, which reads public pages and refuses local, private and Tailscale addresses | No prompt. Automations and sub-agents get a few searches and no fetch in Pocket Agent, and no web access in Free. |
| Device | status, list apps, open app | Opening an app asks |
| Screen control | read screen, screenshot, tap, type, scroll, swipe, back/home | Every action asks. You can choose "allow for this task" per tool. |
| Memory | `memory` (MEMORY.md / USER.md), `skill_view`, `skill_manage`, `session_search` | Memory and skill writes run without asking in a live chat, and are refused in unattended runs |
| Automations | list, create, pause, resume, delete scheduled tasks | Changes ask |
| Sub-agents | `delegate_tasks`: up to 4 parallel read-only research agents | No prompt (read-only) |

When you're in another app, approval prompts appear as an overlay drawn by the accessibility service. Without that service, they arrive as a notification. Tools run one at a time and the loop waits on each approval, so the agent can never tap its own Allow button. Both versions use the same approval gate (`ToolGate`).

## Hermes parity

| Hermes Agent | Pocket Agent |
|---|---|
| MEMORY.md + USER.md, bounded, snapshotted into the prompt at session start | Same files, entry format and size limits. Stored in app-private storage. Visible and deletable on the Memory tab. |
| Self-written skills (agentskills.io) | `skills/<name>/SKILL.md` with frontmatter. The index goes in the prompt; each skill body is loaded when needed. |
| FTS5 session search | SQLite FTS4, which is what Android's built-in SQLite includes |
| Cron scheduler with delivery | AlarmManager with a small schedule syntax (`daily 07:30`, `weekdays 08:00`, `weekly mon 09:00`, `every 2h`, `once <ISO>`). Results come as a private notification. |
| Subagents | `delegate_tasks`, read-only |
| SOUL.md persona | "Standing instructions" in Settings |
| Any model provider | Pocket Agent Free: on-device, your own server, Gemini API or DeepSeek |
| Telegram/Signal/Discord gateway | Deliberately left out: no inbound command channel |

## Privacy and security model

- **Anything read through a tool is untrusted.** That includes SMS, notifications, web pages, files and screen text. The system prompt tells the model to treat it as information, and results that carry other people's text are labeled that way.
- **Unattended runs are read-only.** Automations and sub-agents only receive tools that can't change anything. They also can't write memory or skills, so text read while nobody is watching can't plant instructions for later.
- **Data at rest** is in app-private, credential-encrypted storage, including downloaded models. GrapheneOS file-based encryption keeps it unreadable until first unlock. The app isn't direct-boot aware, so automations don't run before you unlock after a reboot. Backups are disabled.
- **Screenshots of the app are blocked by default** (FLAG_SECURE), which also hides chats from Recents.
- **Lock screen:** notifications show only that something happened, never the content.
- **Wipe all agent data** in Settings deletes keys, memory, skills, history, automations, the workspace and, in the free version, downloaded models and model choices.
- **What leaves the phone:** your prompts, tool results, the memory snapshot and skill index, and screenshots when the screenshot tool runs.
  - Pocket Agent sends these to Anthropic's API only, or in bridge mode to your own Claude Code session.
  - Pocket Agent Free sends them nowhere with an on-device model, to your own server, or to Google or DeepSeek, depending on the backend you choose.

## Model and API (Pocket Agent)

- Model `claude-opus-5` with adaptive thinking (summaries shown in the chat) and configurable effort.
- Streaming, with prompt caching. The system prompt and the tool list stay byte-stable through a chat so they keep hitting the cache.
- Server-side refusal fallbacks (`fallbacks: "default"`, beta `server-side-fallback-2026-07-01`) are on. If the model declines, the API continues on a fallback model in the same request. Remove `.fallbacksDefault()` in `app/src/claude/.../AgentLoop.kt` if you don't want that.
- Uses the `anthropic-java` SDK (beta Messages namespace), which is only in the `claude` flavor.

## Tests

```bash
./gradlew :app:testClaudeDebugUnitTest :app:testFreeDebugUnitTest
```

Both versions run the bridge and schedule tests.

The `claude` flavor adds:
- `RequestShapeTest`: the exact API request, checked offline.
- `AgentLoopLiveTest`: real API calls, a few cents' worth. It covers a tool round trip, a denied WRITE tool, history replay across turns, and that the request shape is accepted. It only runs when you opt in:
  ```bash
  POCKET_AGENT_LIVE_TEST=1 ANTHROPIC_API_KEY=sk-ant-... ./gradlew :app:testClaudeDebugUnitTest --tests '*AgentLoopLiveTest*'
  ```

The `free` flavor adds:
- `BackendAdvisorTest`: recommendations against preferences, device and server memory, and licenses.
- `ChatAgentLoopTest`: the shared tool loop, with approvals, rollback, reasoning replay, bad arguments and images.
- `ChatStreamAccumulatorTest`: streaming formats from OpenAI-style servers, Ollama, DeepSeek and inline think tags.
- `FetchUrlToolTest`: private-address refusal and HTML-to-text conversion.

`BridgeServerTest` starts the real bridge server on your computer's loopback interface and uses the MCP Kotlin client to check four things:
- a missing or wrong token gets 401
- tools are listed
- reads run
- the approval gate, including the 15-minute window

`BridgeServerDeviceTest` runs the same server on Android's runtime, on a device or emulator:

```bash
./gradlew connectedClaudeDebugAndroidTest
./gradlew connectedClaudeReleaseAndroidTest -Pminify -PtestRelease
```

The second command tests the R8-shrunk release. `-PtestRelease` adds `app/proguard-test-release.pro`, which keeps only what the instrumentation APK borrows from the app.

## Known limits

- **Pocket Agent release APK size:** about 25 MB after R8 shrinking, mostly the Anthropic SDK's model classes. `app/proguard-rules.pro` keeps them whole because Jackson reaches them through reflection.
- **On-device speed:** on the phone, models run on the CPU only. The Pixel 10's GPU driver computes some llama.cpp formats incorrectly, and its NPU needs Google Play. Speed hasn't been measured on a Pixel 10 yet. Expect a wait before the first word on long prompts, especially with 9B and 12B models.
- **Phone-sized model limits:** they handle simple, single-step requests well and get lost in long multi-step ones. On-device models can't see images; the screenshot tool describes that and points to `read_screen`. The on-device context is 12,288 tokens, so start a new chat when it fills up.
- **Keep the app open while a model downloads.** An interrupted download resumes where it stopped.
- **Apps that set FLAG_SECURE** return black screenshots. `read_screen` usually still works on them.
- **Changes need a new chat:** a chat's model, instructions, memory and skill index are fixed when the chat starts. Use **New chat** to pick up changes.
- **Long screen-control sessions** resend earlier screenshots on every request (when the model can see images). Start a new chat for unrelated tasks.

## License

Copyright 2026 Sovereign Edge Inc.

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE).

llama.cpp is MIT-licensed. Model weights are under their own licenses, listed per model in the app.
