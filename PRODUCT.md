# TAK GPT WearTAK Plugin

## Product

A Wear OS plugin that lets a user chat with TAK GPT, which is a contact on the WearTAK server.

## Confirmed interaction

- The watch interface uses a press-and-hold microphone for voice input.
- Microphone input is transcribed by the bundled offline Vosk English model and submitted on release; speech is never sent to a network speech service.
- With a compatible host, routine local commands do not prompt; alerts and deletions require host-owned confirmation over TAK GPT. Unclassified commands are unavailable.
- "Clear recent point" selects the most recent local point; "clear point labeled Pizza" targets the exact unambiguous title. Both require host confirmation.
- Accepted point requests show the affiliation and title but do not claim placement is complete.
- Supported screen commands include "open chat", "open map", "open alerts", "open points", "open bloodhound", "open settings", and "open plugins". Availability depends on the WearTAK host.
- With a compatible host, "open Jumpmaster", "open LACE", "open MOPP", "open Sextant", and "open TAK CAD" request the matching connected plugin. Add "Dev" or "Release" when both editions are available; ambiguous matches are not opened.
- Chat is disabled until a private route to TAK GPT can be verified.
- Do not display fabricated replies or imply a message was sent when routing is unavailable.
- Voice logs are opt-in. The Logs switch enables or disables recording; touch and hold it to review, share, or clear up to 100 recognized phrases and their outcomes. It stores no audio and does not include them in backups. When a compatible WearTAK host is connected, “Send log to contact” hands the log to WearTAK for its privacy warning, recipient selection, and explicit approval. Local Wi-Fi transfer uses unencrypted HTTP. A transfer is not confirmed received without a recipient acknowledgement.

## Integration boundary

WearTAK's `chatDispatchV1` uses GeoChat and active transports. A contact callsign is routing metadata, not a confidentiality guarantee, so TAK GPT prompts must not use that route.

## Current state

Voice input supports local commands when the host provides the in-context confirmation extension. Other messages fail without dispatch; there is no verified private TAK GPT connection or in-plugin reply display.
