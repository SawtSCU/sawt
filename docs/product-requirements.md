# Sawt (صوت) – Requirements Document

Oct 17, 2026 · @omar

## 1. Overview

Sawt is an Android phone app paired with an 8-channel forearm EMG armband and IMU sensor that turns Egyptian Sign Language into spoken Egyptian Arabic, so a Deaf or speech-impaired person can hold a conversation without a human interpreter.

This product uses an Android phone, an 8-channel EMG armband, and an IMU sensor.

## 2. Hybrid architecture

Translation runs on a server in the normal (online) mode, and a small on-device model.

The armband streams to the phone. With a connection, the phone preprocesses the signal (via the native `libs/preprocessing` library), detects the end of each sentence, uploads that sentence's preprocessed window in one request, and receives a streamed reply: the Arabic text first, then high-quality server neural TTS audio; without one (or when server latency exceeds ~3 seconds), the small streaming model on the phone processes the stream locally and speaks using Android on-device TTS. Both paths immediately display the translated text and synthesize speech upon sentence completion.

| Situation              | What runs                                                                                                                                                                                                            |
| ---------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Online, any phone      | Large streaming model on the server for translation and speech-to-text; server neural TTS for Egyptian Arabic speech; phone does Bluetooth, native preprocessing (`libs/preprocessing`), audio playback, and screens |
| Offline, capable phone | Small streaming model on the phone for a limited set of phrases; Android on-device TTS; phone’s own speech recognizer if it is good enough                                                                           |
| Offline, weak phone    | No translation model; phone runs only local features with on-device TTS                                                                                                                                              |

On first launch the app tests the phone and decides whether it can run the small model. At run time it uses the server when a connection exists and falls back to the on-device model when it does not. The app shows the current mode and warns that offline vocabulary and accuracy are limited.

### Onboarding and First-Time Setup Sequence

On first launch, account registration captures First Name, Last Name, Email, Password, and Password Confirm (without requesting a phone number upfront). Immediately after account creation, a post-signup profile step captures the user's Egyptian mobile phone number and language selection (`lang`: Egyptian Arabic audio output, Egyptian Sign Language dialect, and English interface language).

Following profile completion, the app presents the first-time setup sequence in this exact sequential order:

1. **Connection**: Armband pairing over Bluetooth Low Energy (BLE) and 8-channel sEMG/IMU sensor link check .
2. **Calibration**: Sensor placement guidance and guided movement calibration to normalize signals per user
3. **Emergency Setup**: Emergency contacts, custom distress message, and SMS/GPS settings.
4. **Check Phone Compatibility**: On-device capability benchmark and offline model profiler to determine offline BiLSTM streaming readiness.

## 3. Features

### F1. Sign-to-speech translation

**What it is.** The user signs a sentence wearing the armband, and the app speaks the translation in Egyptian Arabic. To keep conversational delay low, the phone continuously preprocesses sensor data via a native library (`libs/preprocessing`) and detects when the user finishes a sentence. It then uploads that sentence's preprocessed signal window in a single HTTPS request over TLS 1.3, and the server streams the reply back as Server-Sent Events: the Egyptian Arabic text as soon as it is decoded, followed by speech audio in small chunks so playback starts before synthesis finishes. Upload of one sentence takes tens of milliseconds, and the current sign model classifies a whole gesture, so streaming chunks during signing would not reduce latency; continuous uplink will be revisited if an incremental streaming model (such as BiLSTM + CTC) ships. Online mode streams high-quality neural server TTS audio, while offline mode uses Android on-device TTS.

Model inference operates strictly and solely on the synchronized 8-channel sEMG and 6-axis IMU signal stream. Context hints (coarse location categories, conversation topics, and phrase keywords) are completely eliminated from the translation pipeline. This removes cognitive friction prior to signing, prevents model vocabulary biasing, and preserves user privacy by design while ensuring translation accuracy is driven exclusively by sensor signal fidelity and user calibration.

**Scenario.** Mona is Deaf and needs a headache medicine. At the pharmacy she signs her question. The phone sends her preprocessed sentence to the server, and immediately upon finishing her sentence, the phone plays the synthesized Egyptian Arabic translation. The pharmacist answers by voice and Mona reads the reply (see F5). Later, in a tunnel with no signal, the app switches to the offline model and still handles her most common phrases using on-device TTS.

**Key requirements**

- Translate whole sentences and output Egyptian Arabic text and speech (server neural TTS online; Android on-device TTS offline).
- Use the server streaming model when a connection exists; fall back to the on-device model when disconnected or when server latency exceeds ~3 seconds.
- Show which mode is active (online or offline) at all times.
- Translate strictly and solely from sensor signals (synchronized 8-channel sEMG and 6-axis IMU) without context hints, location categories, or phrase keywords.

### F2. Sensor connection and hands-free gesture controls

**What it is.** The app pairs with the 8-channel EMG armband over Bluetooth Low Energy (BLE), receives the synchronized EMG and IMU stream, and time-stamps it. A status panel shows connection status, battery level, and electrode contact quality, with automatic reconnection if Bluetooth drops.

Translation control is completely hands-free via armband gestures. The user activates, pauses, and stops translation entirely through gestures performed with the band (e.g. start gesture, stop gesture, or fist-clench / natural pause to delimit sentences).

Translation only runs between start and stop gestures. This saves battery, minimizes data, and prevents accidental translations from everyday hand movements, while the phone screen reflects the active state in real time.

**Scenario.** Karim is at a bank counter with his phone propped on the desk. He performs a control gesture on his armband to activate translation, signs his request, and uses a stop gesture when finished. The phone screen reflects the state transitions instantly.

**Key requirements**

- Pair, stream, and auto-reconnect over Bluetooth with synchronized EMG and IMU streams.
- Hands-free translation control driven entirely by armband gestures (start, stop, sentence completion) with continuous gesture activity detection.
- Real-time visual status indicator and in-context warning banners on active screens for translation state, battery level, disconnection, and per-channel contact quality.

### F3. Real-time translation display and immediate speech

**What it is.** As soon as the user completes signing a sentence, Sawt renders the translated Egyptian Arabic text in large, clear type on screen and immediately speaks it aloud via synthesized speech.

There is no confirm mode in gesturing and no auto-speak delay. Gesturing flows naturally and continuously: the model decoder finalizes the translation upon sentence boundary detection, the translation is rendered on screen, and speech playback begins immediately without requiring confirmation gestures, button taps, or delay timers.

In online mode, high-quality server neural TTS audio is received alongside the translated text and played immediately; offline mode falls back to Android on-device TTS.

**Scenario.** Mona signs that her headache started two days ago. As soon as she finishes her gesture, the translated sentence appears in clear Arabic text on her phone and is immediately spoken aloud to the pharmacist in natural Egyptian Arabic voice, keeping the dialogue flowing without artificial pauses or confirmation interruptions.

**Key requirements**

- Display the translated sentence clearly in large type upon sentence completion.
- Synthesize and play speech immediately with zero confirm mode and zero auto-speak delay.
- Seamlessly stream server neural TTS audio online and fall back to Android on-device TTS offline.

### F4. Sensor calibration

**What it is.** EMG signals differ between people (arm size, skin, muscle strength) and change if the armband sits a centimeter away from its last position. Calibration adapts the system to the current wearer. On first use, the app shows where and how to wear the band, checks that all 8 channels read a good signal, and asks for a few basic hand movements, each repeated two or three times. It then normalizes the signal to that user's range (applied by `libs/preprocessing` on the phone) and reports a quality result (good, acceptable, redo).

Calibration takes two to five minutes and can be repeated whenever the user re-wears the band. Light calibration (channel check and normalization) is part of the first release and runs locally on the phone. Fine-tuning the model on the user's own data is a possible later step and would run on the server with user consent.

**Scenario.** Omar borrows his friend's armband to try Sawt. Before signing anything, the app walks him through placement and a short movement routine. Without it his first translations would be poor; after it, they are noticeably more accurate. We will measure that difference on new users before and after calibration.

**Key requirements**

- Guide placement, check channel quality across all 8 channels, and normalize the signal per user.
- Show a clear quality result and allow re-calibration at any time.
- Work offline, since it runs locally on the phone.

### F5. Hearing person’s speech as text

**What it is.** Sawt so far goes one way: the user signs and the phone speaks. F5 adds the reply. The phone’s microphone listens to the person in front of the user, converts their speech to Egyptian Arabic text, and shows it in large type. The phone vibrates when a reply arrives so the user does not have to keep watching the screen.

Online, a server speech-to-text model on the GPU worker gives the best accuracy on Egyptian Arabic. Offline, the phone’s built-in speech recognizer is used where available; its accuracy on Egyptian dialect is likely lower and must be tested. If the sound is unclear or confidence is low, the app shows a clear audio warning notice so the user can ask the speaker to repeat.

**Scenario.** At the doctor’s office, Mona signs that she has a headache. The doctor answers, “Take it after meals, twice a day.” The sentence appears on the phone in large text and the phone vibrates. She reads it, signs her next question, and the conversation continues without a written note or an interpreter.

**Key requirements**

- Convert nearby speech to Egyptian Arabic text and display it in large type.
- Vibrate with distinct haptic feedback when a reply arrives.
- Warn when audio quality or recognition confidence is too low to trust.

### F6. Conversation history and favorites

**What it is.** Every translated sentence and hearing partner reply can be viewed in a responsive, chat-style conversation interface grouped by date and searchable. Users can permanently hard-delete any message from local storage on the spot.

Favorite phrases are sentences the user says often, such as “Please write it down, I am Deaf” or “I want to book an appointment”. They are grouped (doctor, bank, transport, work) and spoken with one tap, with no signing and no server. Favorites and history work fully offline, acting as a safety net when translation is unavailable.

**Scenario.** Karim opens his conversation history to review his doctor's advice, uses quick search to locate an older note, and deletes an accidental entry, which is permanently erased on the spot. Later at the pharmacy, he uses his offline favorite phrases to request his prescription with one tap.

**Key requirements**

- Store conversations locally in a Room database with date grouping and real-time search.
- Immediately and permanently hard-delete messages from local storage with no leftover trace.
- Create, categorize, and speak favorite phrases with one tap fully offline.

### F7. Emergency gesture

**What it is.** In danger, a Deaf user cannot call out for help. F7 lets them trigger an emergency action with one distinctive gesture or an always-visible on-screen button. The phone speaks a preset message aloud (for example “I am Deaf and need help”), shows it full screen so bystanders can read it, and sends an SMS with the user’s location link to saved contacts. The user chooses the contacts and the message during setup.

False alarms are the main risk. The gesture must be unusual enough not to happen by accident, and a short countdown with a large cancel button appears before sending, with a “send now” option. F7 uses the phone’s own speech (offline Android TTS), SMS and GPS, so it works offline and does not depend on the server. We do not call emergency services automatically in the first release; this is a scope decision to confirm.

**Scenario.** Omar is in a street accident and cannot speak. He makes the emergency gesture. His phone announces that he is Deaf and needs help, shows the same words on screen for the people around him, and his family receives his location by SMS within seconds.

**Key requirements**

- Trigger by gesture and by on-screen button.
- Speak and display the message, and SMS the location to saved contacts.
- Work with no internet and include a cancel countdown to prevent false alarms.

### F8. Offline mode

**What it is.** Offline mode keeps the app useful with no connection or when server streaming latency exceeds the threshold (~3 seconds). It has two levels. On a capable phone, the small on-device streaming model translates a limited set of phrases, and a local speech recognizer handles replies where it is good enough. On a weak phone, or when the small model is too slow, the app runs with no model at all and offers F6 (history and favorites) and F7 (emergency).

On first launch the app tests the phone (memory, speed on a sample input) and chooses a level. The app always tells the user which mode it is in and that offline accuracy and vocabulary are limited. If the connection drops or times out during a sentence, the app displays a clear banner and switches modes gracefully instead of failing silently.

**Scenario.** Karim travels to a village with weak coverage. The app shows “Offline mode: limited vocabulary”. His common phrases still translate on the phone, and his favorites and emergency button work on any device. When coverage returns, the app switches back to the server model by itself.

**Key requirements**

- Detect connectivity and device capability and pick the right mode automatically.
- Fall back to on-device streaming model if server latency exceeds ~3 seconds.
- Show the current mode and its limits clearly.
- Keep F6, F7 and F4 (channel check) fully working with no connection.

## 4. Work division: Mobile, AI, Backend

| Feature                                   | Mobile                                                                                                                                                                                                                                                                     | AI                                                                                                                                                                                                                 | Backend                                                                                                                                                                       |
| ----------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| F1 Sign-to-speech translation             | Receive sensor stream, run native preprocessing (`libs/preprocessing`), detect sentence end and upload each sentence to the API, run small on-device streaming model, trigger audio playback (server neural TTS online / Android TTS offline), online/offline and latency fallback switching | Train streaming BiLSTM + CTC model architecture (incremental encoder + decoder); compress into small model; export both; maintain golden test vectors for Rust preprocessing library; measure latency and accuracy | Translation API: receive one preprocessed sentence, return Arabic text, then stream server neural TTS audio (HTTPS + Server-Sent Events, TLS 1.3); latency logging |
| F2 Sensor connection and gesture controls | Bluetooth pairing, streaming, time-stamps, auto-reconnect, status screen, simplified start/stop session states and in-context hardware warnings                                                                                                                            | Start and stop gesture detection and continuous gesture activity classification; test for false triggers                                                                                                           | None                                                                                                                                                                          |
| F3 Translation display & immediate speech | Real-time text display, immediate speech playback (zero confirm mode or auto-speak delay)                                                                                                                                                                                  | Optional confidence score for each sentence                                                                                                                                                                        | Return the confidence score with the response, if provided                                                                                                                    |
| F4 Calibration                            | Placement guide, channel check, per-user normalization parameters applied in `libs/preprocessing`, quality result                                                                                                                                                          | Choose the normalization method; compare accuracy before and after on new users                                                                                                                                    | Optional: store per-user settings with consent; run fine-tuning later                                                                                                         |
| F5 Speech-to-text                         | Microphone capture, large-text display, distinct haptic vibration, audio quality warnings, local recognizer fallback                                                                                                                                                       | Pick and test Egyptian Arabic speech-to-text models, online and offline                                                                                                                                            | Speech-to-text endpoint on GPU worker (hosted model or proxy to a service)                                                                                                    |
| F6 History and favorites                  | Local database (Room), immediate clean local hard delete, interactive chat UI for signed translation history, offline categorized favorite phrases                                                                                                                         | None                                                                                                                                                                                                               | Account settings and favorite phrases sync                                                                                                                                    |
| F7 Emergency gesture                      | Gesture and button trigger, countdown, on-device speech (TTS), full-screen message, SMS, GPS                                                                                                                                                                               | Choose a distinctive gesture; measure the false-trigger rate                                                                                                                                                       | None                                                                                                                                                                          |
| F8 Offline mode                           | Detect connection and device capability, load small streaming model, manage latency timeout fallback (~3s), show mode banner                                                                                                                                               | Deliver small streaming model and supported phrase list; set quality threshold for “device is capable”                                                                                                             | Host versioned model files for download and update                                                                                                                            |

### Integration points between teams

- **Signal format:** sample rate, channel order, bit depth, and scaling are defined once and shared by Mobile, Hardware, and AI. EMG and IMU share one synchronized clock.
- **Preprocessing:** runs strictly on mobile via the shared native Rust library (`libs/preprocessing`) through JNI / UniFFI bindings. The server performs zero preprocessing on translation requests. Golden test vectors are maintained in contracts and verified in CI across Android and AI training repositories to guarantee mathematical parity.
- **API contract:** one HTTPS `POST /api/v1/translations` per sentence over TLS 1.3, carrying the preprocessed, rest-normalized signal window (filtered sEMG and the common-grid feature stream); calibration is applied on the phone and is not sent. Translation inference is signal-only, driven exclusively by the synchronized 8-channel sEMG and 6-axis IMU stream; all context parameters (coarse location categories, conversation topics, phrase keywords) are strictly excluded from the contract. The response is a Server-Sent Events stream: Arabic text with an optional confidence score, then server neural TTS audio chunks. Precise coordinates are strictly excluded from the translation API.
- **Model files:** AI delivers a versioned on-device model; Backend hosts it in object storage with a signed manifest; Mobile downloads and checks the version and checksum before activating.
- **Sync API:** Mobile syncs user settings, emergency configuration, and favorite phrases with PostgreSQL via PowerSync and the Spring Boot upload connector.

## 5. Non-functional requirements, roadmap, risks and open questions

The biggest unknowns are accuracy on new users and the delay of the online path, so both are measured early on a real phone.

### Non-functional requirements

- **Latency:** time from the end of a sentence to speech is measured on the real path (sensor, phone, network, server, speech). The target is set after the first measurement. A server timeout of ~3 seconds triggers fallback to the on-device model.
- **Privacy & Sensor Non-Retention:** Raw camera frames and video feeds are strictly processed in transient memory and are never stored locally or transmitted for persistent storage. Raw sEMG/IMU signals are never stored persistently by the translation path. Model inference operates strictly on sensor signals with zero location or context hint dependencies.
- **Security Architecture & Encryption:** All network communications with inference and synchronization backends enforce TLS 1.3 / HTTPS. Cloud access is guarded by OAuth2 and short-lived JWT bearer tokens.
- **Right to Erasure (Account & Data Deletion):** Users can permanently delete their account and purge all associated cloud preferences, favorites, emergency settings, and local conversation data at any time.
- **Accessibility:** large text, high contrast, responsive chat styling, and vibration feedback in every screen.
- **Reliability:** Bluetooth auto-reconnect, clear messages when the connection drops, and a safe fallback to offline mode.
- **Battery:** translation runs only between a start and a stop.
- **Device support:** the minimum supported phone is decided from tests on a low-end device.
- **Accuracy reporting:** online and offline models are reported separately, on users not seen during training.

### Risks

| Risk                                                  | Effect                     | Mitigation                                                                                                                                                |
| ----------------------------------------------------- | -------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Accuracy drops for new users or when the band shifts  | Wrong translations         | Calibration (F4); training data from many people and several wearing sessions; test on unseen users                                                       |
| Online delay is too long for conversation             | Slow, awkward talk         | Detect sentence end on the phone and upload immediately; stream the text, then TTS audio in chunks so playback starts early; measure and fall back at ~3 s |
| Small offline model is weak or slow on some phones    | Offline mode unusable      | Limited vocabulary; device capability test; fall back to model-free mode                                                                                  |
| Network or server fails during a demo                 | Failed presentation        | Offline model as backup and a recorded demo                                                                                                               |
| Signals and speech leave the phone                    | Privacy concern            | Encrypted transport, ephemeral RAM sessions, and clear disclosure that online translation runs on the server                                              |
| Little Egyptian Sign Language data exists             | Weak models                | Collect our own data; work with interpreters or a Deaf association                                                                                        |
| Emergency gesture triggers by accident                | False alarms, lost trust   | Distinct gesture, countdown with cancel, on-screen buttons                                                                                                |
| Sensor ambiguity or noise without context hints       | Incorrect word choice      | Multi-channel sEMG + 6-axis IMU sensor fusion captures fine muscle contractions and wrist kinematics; robust calibration (F4) normalizes signals per user |
