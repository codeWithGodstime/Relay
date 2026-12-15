# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Current state

The repo contains only `design/relay-design-system.md` (the Relay design system, tokens, screen list, and Stitch prompt). No application code, no git repository, and no build tooling exist yet. Everything below under "Planned architecture" is the intended design, not something already built. Update this file once the scaffold lands.

## Product

Relay is a 1:1 and group messaging app for Nigerian mobile numbers (+234) only. Phone numbers are the identity. Auth is basic auth for the MVP, with a one-time code step in the design (see the design doc's Verify code screen). Messages are end-to-end encrypted with libsignal.

## Planned architecture

Monorepo with two apps:

- **Backend:** Django, with settings split into `base`, `local`, and `production` modules. SQLite3 is the first database; switching to another database later should only touch `production` settings.
- **Mobile client:** Kotlin app. Screens follow `design/relay-design-system.md` (390 x 844, Inter, the colour tokens listed there, screens 1 to 10).

Design constraints that affect code:

- **No file uploads** in the current scope. Do not add upload endpoints or media handling.
- **Message types in scope:** replies, reactions, start conversation, and chat. Models and API should be shaped around these.
- **Encryption:** libsignal handles session setup and message encryption on the client. The server relays ciphertext and must not need plaintext to route or store messages.
- **Phone rules:** accept `0XXXXXXXXXX` (11 digits starting with 0) or `+234` followed by 10 digits. Store and display in `+234` form. Validation happens in the UI and on the server; the server is the authority.

## Stitch design source

The screens were designed in Stitch (project `12099491652211047995`). The Stitch MCP is configured but was still connecting at setup time. Use the design doc's tokens as the source of truth if Stitch output drifts from them.

## Open decisions

- Which Django REST approach to use (plain Django views with JSON, or Django REST Framework).
- How libsignal is wired in the Kotlin client (library dependency and key storage).
- Monorepo tooling: a single Gradle build for Kotlin plus a Python project for Django, or a root task runner.
