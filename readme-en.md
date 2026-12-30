<p align="center">
  <img src="assets/branding/exports/avatar-circle-512.png" width="180" height="180" alt="Tavern Player mascot with white hair and red eyes">
</p>

<h1 align="center">Tavern Player</h1>

<p align="center">
  <strong>Just characters. Just chat.</strong><br>
  Step into your character's story on Android.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-8.0%2B-782C40?style=flat-square" alt="Android 8.0 and above">
  <img src="https://img.shields.io/badge/Status-In_Development-54434B?style=flat-square" alt="In development">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0--only-782C40?style=flat-square" alt="AGPL-3.0-only"></a>
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong><br>
  <a href="https://github.com/zvensmoluya/tavern-player/releases">Download APK</a> · <a href="#getting-started">Get started</a> · <a href="docs/README.md">Documentation</a> · <a href="https://github.com/zvensmoluya/tavern-player/issues">Report an issue</a>
</p>

---

Tavern Player is an Android-native roleplay client built for the ecosystem that grew around SillyTavern.

Character cards carry lore, regex, presentation tricks, and years of community experimentation. We want to keep those capabilities without asking players to manage them all.

## Character, preset, model. Then chat.

| Character | Preset | Model |
| --- | --- | --- |
| What you want to experience | How you want it written | Who generates it |
| Bring a character card and its story | Use the built-in default or import a favorite | Connect your model service |

The complicated parts can stay underneath. They don't all need to become settings you manage.

> **Complex characters. Simple product.**

## What you can do today

| | Available capabilities |
| --- | --- |
| **Bring your characters** | Import V1 / V2 / V3 JSON or PNG / APNG character cards. Scan Tavern Shelf to receive cards, world books, or supported presets over the same local network. |
| **Explore their worlds** | Read character definitions, creator notes, and world books. Prepare character images for offline viewing. Add books from your library as conversation extensions. |
| **Step in as yourself** | Set your name, description, and avatar. New conversations capture that identity; each character can have multiple independent conversations. |
| **Find a conversation again** | Early player messages supply the conversation title. Tap the pencil in the list to pick another line you wrote or enter a name. |
| **Export a conversation** | Preview the whole conversation or keep only character replies to leave out writing instructions. Edit the title, replace your name, or select a passage. Save as Word (DOCX), plain text (TXT), or EPUB, copy the text, or open it in a reader. |
| **Choose how replies read** | Use the built-in default or import an ST OpenAI / Chat Completion Preset. Adjust, restore, save copies, and export without losing imported fields. Connect services using supported OpenAI, Anthropic, and Gemini protocols. |
| **Experience authored interactions** | A native input bar accompanies a web message surface. Author HTML/JS runs within declared host capabilities, with compilation-free MVU/EJS preparation. |
| **Keep the conversation going** | Choose greetings, regenerate replies, switch variants, edit history, or fork from an original or edited message and revisit its source. Character snapshots and runtime state persist across process restarts. |

The project is in development. The single-character conversation loop is available; see the [product scope](docs/product-direction.md) and [web runtime contract](docs/web-runtime.md) for compatibility boundaries.

## Getting started

Download the experimental `.apk` from [GitHub Releases](https://github.com/zvensmoluya/tavern-player/releases), open it on Android 8.0 or later, and allow installation from that source when prompted. Choose the APK attachment, not the automatically generated Source code archive.

The experimental app uses a separate application ID and a debug signing key. It can coexist with a future release app, but data is not migrated automatically and a different signature prevents an in-place update. The first build passed compilation, lint, and signature checks; installation and chat on a physical device have not yet been verified. See the [experimental build guide](docs/experimental-build.md).

1. **Import a character.** Pick a PNG / JSON card in the character library, or scan Tavern Shelf. You can browse character content before connecting a model.
2. **Connect a model.** In model settings, add an OpenRouter connection with your API key or choose a custom connection. Select a model and start with the built-in default preset.
3. **Start a conversation.** Open the character details and start a new conversation with one of the card's greetings.

Your default identity, global world books, and imported presets are optional. To build the app from source, see [Development and verification](#development-and-verification).

To keep several models handy, open **模型**, tap **添加模型** under a connection, and star the models you use. In chat, open **更多 → 模型** and pick a model under its connection. All conversations share one selection for new replies, regenerations, and rewrites. The model name appears beside **正在生成…** while the reply is in progress.

Once your draft reaches three lines, you can expand it to full screen. Tap **提示** to add writing guidance for just this reply, such as “Slow down and describe the surroundings.” Guidance requires a message. You can expand it under the sent message to read it again. Retrying or regenerating the same reply reuses the guidance. Later turns and conversation exports omit it.

Tap **改写** under the latest reply to revise the selected version using the current model, preset, and world books. You can add a one-time request such as “Keep the dialogue and trim the scenery.” Switch between versions to compare them. Open **我的 → 改写提示词** to edit the shared prompt in full screen. You can undo a reset before saving.

While waiting for a reply, you can draft your next message, return to the list or browse another conversation. The list shows which conversation is generating. Only one main story reply can run at a time. If a stream ends early, the text stays available with a short explanation.

Open **我的 → 存储空间** to see how much space the conversation database, character files, web resources and older backups use. Each conversation keeps the full request for its latest reply and all alternatives to that reply. The app automatically removes older request details and debug traces after an upgrade. Messages, alternative replies, branches, story state and generation summaries remain available. Rewinding lets you continue the story but cannot recover an expired request.

Enable **我的 → 玩伴** to invite a playmate into a private side chat. Tap the portrait beside the composer to share a reaction, ask how to reply, or type your own message. Sending a message makes a separate, potentially billable request, even while a main reply is in progress. The playmate reads both sides of the story, excluding unfinished streams. You can limit the history and share specific character settings and world book entries. Side chats and sharing choices are saved separately for each conversation and playmate character.

Edit the built-in playmate’s name and personality under **内置玩伴人设**, or invite a character card. **聊天要求** applies to every playmate and stays in effect across preset changes. The default asks for direct conversation without narration or stage directions. Both editors can restore their defaults. In the side chat, **更多 → 玩伴上下文** lets you search the latest request by source or content while it remains in memory.

The playmate follows your main model by default and can use a different connection, model, and player identity. Its preset library is separate. Import a preset or copy one from the main library. Under **批量调整**, search prompts or text processing rules, delete selected entries, keep only selected entries, or remove disabled entries. The last two actions cover the entire category, including hidden search results. Check the preview before confirming. You can undo a deletion before the next edit. Save the draft to apply it.

Enable background reply notifications under **My** to hear when a reply finishes, ends early or fails while the app is in the background. Notifications hide names and chat content. Tap to return to the conversation. Android may stop the app before a reply finishes.

## Capability and compatibility details

<details>
<summary><strong>Content, presets, and conversation state</strong></summary>

- The character world book reader includes the card’s description, personality, scenario, and lore entries, including disabled entries. Edit or restore any of these texts for the current conversation. Lore entries also support original conditions, forced inclusion, and disabling.
- Open an entry in character details to save it as a one-entry book named after that entry, or save a whole attached book from the contents screen. Add an editable copy from the library to another conversation. Manage imports, copies, and the all-conversations setting from the library under My. A conversation's own copy takes precedence until removed.
- Character images are saved in private app storage with pause and retry support. Preparation requires neither a model connection nor Native compilation.
- The built-in default preset can be edited and restored but not deleted. Imported presets and saved copies retain immutable restore points. The active preset is global: each generation captures a snapshot, and switching affects subsequent generations. History display uses the current preset's display regex and `show_thoughts`.
- Open Request parameters in the preset's Quick settings to choose reasoning effort. The model default omits the parameter and may still enable thinking. Turning thinking off requires a Responses model that accepts `none`. Reasoning visibility is independent.
- In Context → Technical details, compare the preset's reasoning effort with the controls Player sent and the reasoning tokens the service reported. The view distinguishes missing usage from zero and shows separate controls for tool follow-ups.
- Responses connections can request a wrapped reply and optionally send the conversation as a tool result. When the service streams argument fragments, Player previews the text before loading interactive pages.
- Presets can supply [structured examples and convert function arguments into reply text](docs/reference/spreset-tools.md). The context inspector shows declarations and sample calls.
- If a preset includes enabled SPreset tool bindings, the chat's More menu lets you authorize the author's code for this conversation. Only enable this for trusted presets. Tools follow prompt switches and conditions, can read and change conversation variables, messages and local world books, and normally send results to the model. Stealth tools finish locally. Preset tools and dice share a limit of one call and one extra billable generation per reply.
- Enable local dice rolls for one conversation in the chat's More menu. This is off by default. If the model chooses to roll, Player sends the result back in up to one additional billable generation request. Check the rolls in the context inspector. Preset tool-to-text conversion takes precedence and pauses dice rolls.
- In either preset library, tap a name to edit without switching, or tap Use to activate it. The current preset stays at the top. Use + to import a file or scan Tavern Shelf. Imports activate immediately, including existing matches. The playmate can also use an independent copy of a main preset.
- Preset switches follow the actual `prompt_order`. Individual request parameters can be disabled while retaining local values; disabled parameters are omitted from compatible requests and exports.
- Player assembles character settings, world books, examples and chat history according to the preset. It sends the result without trimming or blocking it based on token estimates. Long conversations can cost more and may exceed the provider’s context window. Preset macros can still read context length. Reply limits and provider-reported usage remain available.
- The single default identity supplies user attribution and persona macros. The preset determines whether and where its description enters the request; existing conversations retain their identity snapshot. The optional chat avatar switch on the profile tab shows character and player portraits beside their names in both new and existing conversations. It defaults to off.
- History edits can preserve later messages or explicitly truncate them and restore runtime state from the edit point. Message variants, character snapshots, and runtime state are persisted.

</details>

<details>
<summary><strong>Web execution and Shelf</strong></summary>

Importing and Shelf reception do not execute programs or call a compilation model. In a web conversation, enabled helper scripts and eligible author pages run under `player-web-1`. Ordinary HTML does not execute scripts; missing capabilities are reported. Web dependencies are saved as needed and character images are reused.

Conversations use the web message surface. Provider, endpoint, custom headers/body, and credential-shaped fields in presets remain inert imported content and do not change the player's connection.

Shelf reception is available from the character library. Android 17 requests local network permission before the first reception.

The legacy character-card adaptation pipeline (Native Adaptation) is deprecated. New conversations run author pages in a WebView. The conversation list shows web conversations only. Start a new conversation from the character details to play a character previously used in native mode.

See the [architecture](docs/architecture.md) for implementation details, the [web runtime contract](docs/web-runtime.md) for execution and recovery limits, and the [documentation index](docs/README.md) for verification records.

</details>

## Documentation

Most technical documentation is currently in Chinese.

| To learn about | Start here |
| --- | --- |
| Current progress and document organization | [Documentation index](docs/README.md) |
| Product direction and supported behavior | [Product and compatibility scope](docs/product-direction.md) |
| Modules, data, and execution | [Implemented architecture](docs/architecture.md) |
| Author pages, scripts, and recovery limits | [Web runtime contract](docs/web-runtime.md) |
| Mascot artwork, app icons, and exports | [Brand assets](assets/branding/README.md) |

## Development and verification

For an installable trial APK, run `./gradlew.bat :app:assembleExperimental`. It uses a separate application ID and the local debug signing key, so it can coexist with the release app. Data is separate, and a different signing key prevents an in-place update. See the [experimental build guide](docs/experimental-build.md) (Chinese).

Build with the repository's Gradle Wrapper. Configure the Android SDK and make Node.js and npm available on the command line; the build prepares the web and MVU runtime assets.

```powershell
.\gradlew.bat :app:assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

<details>
<summary><strong>Regression checks and local compatibility fixtures</strong></summary>

```powershell
.\gradlew.bat :content-core:test :conversation-core:test :model-gateway:test :app:testDebugUnitTest
.\gradlew.bat lint assembleDebug
```

Optional local character-card compatibility checks accept `-DcommunityCard=<path>`. ST default preset import, export, and reimport checks accept `-DstDefaultPreset=<Default.json path>`. The `source/` directory contains local verification material and is excluded from version control.

</details>

## Open source

Report bugs and suggestions through [Issues](https://github.com/zvensmoluya/tavern-player/issues). See [CONTRIBUTING](CONTRIBUTING.md) for contribution guidance.

SillyTavern built the ecosystem. We're building the player.

The ecosystem is already open. **The player should be too.**

Copyright (C) 2026 Zven · [AGPL-3.0-only](LICENSE)
