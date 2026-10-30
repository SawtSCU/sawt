# Team Contract

Our working agreement for the graduation project. Everyone signs by adding their name below.

## 1. Code and workflow

- **Pull requests:** nobody pushes directly to `main`. Every teammate create a branch.
- **Conventional commits:** commit messages use `feat:`, `fix:`, `docs:`, `refactor:`, `test:`, `chore:`. Branches are named like `feature/auth-login` or `fix/token-expiry`.
- **CI on every PR:** lint and tests must pass before a PR can be merged.

## 2. Documentation

- **Docs:** Requirement and Progress Done Should be documented in `docs/`

- **Diagrams as code:** architecture, flow, and ER diagrams are kept in the repo as Mermaid or draw.io files, not as screenshots.

## 3. Accountability

- **Everyone documents their own work.** Whoever builds a feature writes its docs (what it does, how it works, why it was built that way, how to run or test it).

## 4. Live Sign-to-Voice Phone Calls Agreement

- **Mobile Team:** Responsible for Android Telecom framework integration, `InCallService`, call audio stream routing (injecting synthesized Egyptian Arabic TTS directly into call uplink and streaming downlink audio for real-time transcription), and hands-free call control gestures (answer, end, sign).
- **AI Team:** Responsible for streaming translation latency optimization (<150ms chunk response) and conversational turn-taking detection.
- **Backend Team:** Responsible for low-latency streaming neural TTS worker allocation and real-time STT for in-call bidirectional dialogue.
- **Signal Integrity:** Phone call translation operates strictly and exclusively on synchronized 8-channel sEMG and 6-axis IMU sensor signals with zero context hints.

