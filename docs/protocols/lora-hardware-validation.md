# LoRa modem acceptance checks

Use an isolated test network and record the modem model, firmware, server revision,
maps-lora build, serial settings, region and actual results. Do not record credentials.
The checks below require real hardware. Passing a simulated test does not establish RF operation.

## Setup

1. Start the server with a physical modem in LoRaDevice.yaml and a matching logical
   listener in NetworkManager.yaml. Confirm the daemon loads the configuration before
   investigating radio issues. Check that the serial port is free.
2. For MQTT-SN use local node 2, network 0x4D50 and gateway ID 1. Disable periodic advertising.
   Use node 7 on the peer. Match the P2P parameters between the modems.
3. Read GET `/v1/device/lora/{deviceName}` relative to the REST API root.
   Inspect the physical and endpoint Statistics attributes in the io.mapsmessaging
   JMX domain. Capture starting counter values.

## P2P

Send binary frames over the radio. The hex below represents bytes, not ASCII.
Each frame contains a big-endian 16-bit network ID, source, destination,
application bytes and big-endian CRC-16/CCITT-FALSE over all preceding bytes.
The polynomial is 0x1021 with initial value 0xFFFF, no reflection and no final XOR.

| Action | Expected observation |
|---|---|
| Send `4D5007020301014640` | MQTT-SN 1.2 SEARCHGW receives `4D5002070302018C01` |
| Send `4D5007FF030101E08B` | Broadcast reaches matching listeners. The gateway replies to node 7 |
| Send `4D5007020301014641` | CRC failure increments once. No reply |
| Send `4D50` | Malformed count increments once. No reply |
| Send a valid frame for another network or node | Only the corresponding rejection count increases if no listener matches |
| Unplug and reconnect the modem | State returns to RECEIVING. Repeat SEARCHGW successfully |
| Pause one of two listeners on one modem | The other continues receiving. Closing the last releases the port |

Check GET `/v1/device/lora/{deviceName}/2?networkId=0x4D50` for node 7,
packet counts and signal metadata. Repeat with a second network on node 2.
Verify the two peer lists remain separate.

## LoRaWAN

Use a provisioned node and an application server with access to the test network.
Choose the deployed region, data rate, device class and FPort. Use the node's
supported receive opportunities for downlinks. LoRaWAN does not directly broadcast
between nodes. The MAPS destination byte is inside the application payload.

1. With automatic join enabled verify JOINING then JOINED, and check the network
   server's join record. With it disabled, verify startup sends no join command.
   A pre-joined modem may report UNKNOWN until a join event is observed.
2. POST `/v1/device/lora/{deviceName}/join` to request join or rejoin.
   HTTP 202 indicates the request was queued. Verify the result via GET or JMX.
3. Deliver the SEARCHGW frame as a downlink on the configured FPort and check the
   corresponding GWINFO uplink. Repeat on a different FPort and check portMismatches.
4. Exercise confirmed and unconfirmed sends. Compare acknowledgement counters with
   the modem events. The server ceiling is 249 application bytes or a smaller
   advertised modem limit minus six. Respect any lower limit at the current data rate.
5. Reapply a changed FPort and confirmation setting to the existing binding.
   Verify subsequent traffic uses the new settings. Changing radio settings on the
   existing physical name reopens the shared link. Restart for inventory or binding
   identity changes, including a different device, node or network ID.

## MAVLink

Use a separate MAVLink listener and an isolated simulator with matching network
and node addressing. Set a local system and component ID for outbound operation.
Send a HEARTBEAT and check its decoded topic and correlation data. Use that
correlation data to request a telemetry stream. Verify the simulator receives
REQUEST_DATA_STREAM at the originating node with the configured local identity.
Check that another network with the same peer address does not receive the reply.
