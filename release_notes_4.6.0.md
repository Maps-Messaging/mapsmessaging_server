# MapsMessaging 4.6.0 release notes

Status: Unreleased. Changes since 4.5.0, including supporting libraries and optional integrations.

This release focuses on connection recovery, stored-message reliability and improved device integration. It is particularly relevant to deployments using unreliable network links, persistent messaging, TAK/CoT or CAN/NMEA data.

## Upgrade considerations

- **Java 25 is required.** Include the runtime upgrade in deployment planning.
- **CAN/NMEA output names have changed.** Review dashboards, mappings and downstream applications that use decoded message or field names.
- **CoAP validation is ongoing.** An intermittent high-rate notification test failure remains under monitoring.

## Changes and fixes

- **Connection recovery:** Restores messaging subscriptions after an inter-server connection returns and reduces repeated switching when a connection is unstable.
- **Stored-message protection:** Fixes cleanup that could incorrectly delete messages intended to be kept across storage partitions or memory tiers.
- **Message delivery:** Improves retained-message replay, delayed delivery and recovery, and restores the full message-priority range.
- **Storage reliability:** Fixes a concurrent-read issue that could cause stored-message retrieval to fail.
- **Configuration preservation:** Prevents lists of configuration values from being silently lost when settings are copied or saved.
- **MQTT connections:** Corrects outbound connections with omitted or partial credentials, subject to the receiving server's authentication policy.
- **CoAP transfers:** Corrects large-message transfers, duplicate handling and connection cleanup.
- **TAK/CoT connections:** Uses the server's common connection management for reconnects, certificates and connection settings.
- **CoT message handling:** Improves handling of fragmented or malformed event streams so subsequent valid events can be recovered.
- **CAN/NMEA coverage:** Expands NMEA 2000 decoding and adds J1939 message encoding and decoding.
- **CAN interface reliability:** Corrects interface stop/restart cleanup and keeps multi-frame messages together during transmission.
- **Shared-memory connections:** Adds an option for messaging between applications on the same computer.
- **Drone tasking, where installed:** Prevents pending tasks for the same drone from racing to execute, allows cancellation after disarming, and improves task status reporting during vehicle-mode changes.
- **Windows operation:** Fixes administrator-password setup and persistent-session saves failing on unsupported file operations.
- **Linux maintenance:** Adds scripts for optional daily automatic Maps package updates.
- **Schema management:** Adds paged schema listings so integrations can retrieve large schema collections in smaller batches.
- **Impact monitoring:** Adds H3LIS200DL sensor support for monitoring shocks and impacts across three axes.
- **NFC readers:** Completes DFRobot PN532 support, improving reader discovery, tag detection and recovery after communication failures.
- **Motion sensing and clock detection:** Adds MPU-6050 six-axis motion sensing and improves identification of motion sensors and DS3231 clocks that use the same device address.

- **Direct-connected device reliability:** Improves accuracy and recovery for a broad range of I²C sensors, real-time clocks, displays and other attached peripherals. Fixes potential data errors in measurements, clock functions, device settings and memory operations.
- **More trustworthy device data:** Aligns device-generated JSON schemas with the information actually published, making it easier for applications to interpret measurements and distinguish read-only data from device commands.
- **Expanded hardware coverage:** Improves operation of LED and LCD displays, GPIO and PWM controllers, non-volatile memory, 1-Wire temperature sensors and SPI analogue-to-digital converters.
- **Device integration guidance:** Adds Linux installation, device-specific setup instructions and working examples to the supporting device library, including details of permissions, address conflicts and special hardware requirements.

- **Asynchronous session establishment:** Moves session creation, authentication and recovery away from network selector threads, allowing other connections to continue processing while a session is established. Buffered network traffic resumes once session establishment is complete.
- **Non-blocking session closure:** Separates immediate logical session closure from asynchronous resource cleanup, subscription removal and persistent-session hibernation. Preserves lifecycle ordering when clients reconnect using the same session identifier.
- **Asynchronous destination API:** Introduces completion-aware message storage APIs, allowing protocols and applications to submit publications without blocking while storage and subscription processing complete.
- **MQTT QoS 0 processing:** Moves inbound message storage away from network selector threads, allowing continued packet processing while publication tasks execute asynchronously.
- **MQTT QoS 1 processing:** Processes inbound publications asynchronously and sends PUBACK only after successful publication processing, preserving acknowledgement ordering and MQTT 5 subscriber-interest reporting.
- **MQTT QoS 2 processing:** Introduces lightweight, destination-owned single-message transactions for MQTT 3.1, 3.1.1 and 5.0, reducing reliance on the general-purpose transaction mechanism. Separates asynchronous message preparation, commit and abort operations, with transaction state managed by the session.
- **Inbound publication flow control:** Introduces bounded publication credits to prevent asynchronous publishers from overwhelming the messaging engine. Network reads are suspended when capacity is exhausted and automatically resumed as capacity becomes available.
- **Engine task scheduling:** Extends destination task scheduling to support asynchronous execution and completion notification, reducing blocking between network, storage and subscription processing threads.
- **Subscription lifecycle management:** Improves concurrency control across subscription registration, removal, session expiry and destination cleanup, reducing the potential for races during simultaneous publishing and subscription changes.
- **Shared subscription isolation:** Corrects shared subscription identity and lifecycle management, allowing independent subscription groups and selectors to coexist on the same destination and session.
- **Retained-message protection:** Preserves outstanding subscriber deliveries when retained messages are replaced. Reconnecting persistent subscribers resume outstanding deliveries in order rather than receiving retained messages ahead of their existing backlog.
- **Network buffer ownership:** Improves selector-thread ownership of packet processing, fragmented network reads and buffered packet replay during asynchronous connection establishment and publication flow control.
- **Persistent delivery state:** Improves session-owned packet identifier management, delivery recovery and subscription ownership, reducing dependencies between individual network connections and persistent messaging state.
