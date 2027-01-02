/*
 *
 *  Copyright [ 2020 - 2024 ] Matthew Buckton
 *  Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 *
 *  Licensed under the Apache License, Version 2.0 with the Commons Clause
 *  (the "License"); you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at:
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *      https://commonsclause.com/
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.mapsmessaging.network.io.impl.lora;

import io.mapsmessaging.dto.rest.config.network.SerialDeviceDTO;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.io.impl.serial.management.SerialPortListener;
import io.mapsmessaging.network.io.impl.serial.management.SerialPortScanner;
import com.fazecast.jSerialComm.SerialPort;

/** One scanner registration per physical modem, shared by its logical endpoints. */
final class LoRaPortRegistration implements SerialPortListener {

  private static final Logger LOGGER = LoggerFactory.getLogger(LoRaPortRegistration.class);
  private final String name;
  private final String portName;
  private final String serialNumber;
  private volatile LoRaDevice device;

  LoRaPortRegistration(LoRaDevice device, SerialDeviceDTO serial) {
    this.device = device;
    name = device.getName();
    serialNumber = serial.getSerialNo();
    String port = serial.getPort();
    portName = serialNumber == null || serialNumber.isBlank() ? port.substring(port.lastIndexOf('/') + 1) : null;
  }

  void register(SerialPortScanner scanner) {
    SerialPort available;
    if (portName == null) {
      LOGGER.log(ServerLogMessages.LORA_PORT_REQUEST, name, "number", serialNumber);
      available = scanner.addBySerial(serialNumber, this);
    } else {
      LOGGER.log(ServerLogMessages.LORA_PORT_REQUEST, name, "port", portName);
      available = scanner.add(portName, this);
    }
    if (available != null) {
      bind(available);
    }
  }

  void unregister(SerialPortScanner scanner) {
    // del("") would remove every serial-number listener. Retire this callback instead.
    device = null;
    if (portName != null) {
      scanner.del(portName);
    }
  }

  @Override
  public void bind(SerialPort port) {
    LoRaDevice current = device;
    if (current != null) {
      current.bind(this, port);
    }
  }

  @Override
  public void unbind(SerialPort port) {
    LoRaDevice current = device;
    if (current != null) {
      current.unbind(this, port);
    }
  }

  @Override
  public String getName() {
    return name;
  }
}
