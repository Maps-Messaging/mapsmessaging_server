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

package io.mapsmessaging.network.io.impl.ssl;

import io.mapsmessaging.dto.rest.config.network.impl.TcpConfigDTO;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.admin.EndPointManagerJMX;
import io.mapsmessaging.network.io.BufferedReadEndPoint;
import io.mapsmessaging.network.io.EndPointConnectedCallback;
import io.mapsmessaging.network.io.EndPointServer;
import io.mapsmessaging.network.io.EndPointServerStatus;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.io.impl.Selector;
import io.mapsmessaging.network.io.impl.tcp.TCPEndPoint;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.Status;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.security.Principal;
import java.util.List;

public class SSLEndPoint extends TCPEndPoint implements BufferedReadEndPoint {

  private final ByteBuffer encryptedOut;
  private final ByteBuffer encryptedIn;

  //
  // Required by the Handshake Manager
  SSLHandshakeManager handshakeManager;
  SSLEngine sslEngine;

  public SSLEndPoint(long id, SSLEngine engine, SocketChannel accepted, Selector select, EndPointConnectedCallback callback, EndPointServerStatus endPointServerStatus, List<String> jmxParent) throws IOException {
    super(id, accepted, select, endPointServerStatus, jmxParent);
    sslEngine = engine;
    logger.log(ServerLogMessages.SSL_CREATE_ENGINE);
    int sessionSize = sslEngine.getSession().getPacketBufferSize();
    logger.log(ServerLogMessages.SSL_ENCRYPTION_BUFFERS, sessionSize);
    encryptedOut = ByteBuffer.allocateDirect(sessionSize);
    encryptedIn = ByteBuffer.allocateDirect(sessionSize);
    init(engine, callback);
    sendBuffer(ByteBuffer.allocate(0)); // Kick off the SSL handshake
    registerHandshakeSelection();
  }


  public SSLEndPoint(long id, SSLEngine engine, Socket socket, Selector select, String authConfig, EndPointServer server, EndPointManagerJMX managerMBean) throws IOException {
    super(id, socket, select, authConfig, server, managerMBean);
    sslEngine = engine;
    logger.log(ServerLogMessages.SSL_CREATE_ENGINE);

    int sessionSize = sslEngine.getSession().getPacketBufferSize();
    logger.log(ServerLogMessages.SSL_ENCRYPTION_BUFFERS, sessionSize);
    encryptedOut = ByteBuffer.allocateDirect(sessionSize);
    encryptedIn = ByteBuffer.allocateDirect(sessionSize);

    init(engine, null);
  }

  private void init(SSLEngine engine, EndPointConnectedCallback callback) throws SSLException {
    sslEngine = engine;
    sslEngine.setUseClientMode(callback != null);

    logger.log(ServerLogMessages.SSL_HANDSHAKE_START);
    logger.log(ServerLogMessages.SSL_HANDSHAKE_READY);
    sslEngine.beginHandshake();

    long timeout = 0;
    if (callback != null && getConfig().getEndPointConfig() instanceof TcpConfigDTO tcpConfig) {
      timeout = tcpConfig.getTimeout();
    }
    handshakeManager = new SSLHandShakeManagerImpl(this, callback, timeout);
  }

  @Override
  public void close() {
    SSLHandshakeManager currentManager = handshakeManager;
    if (currentManager instanceof SSLHandShakeManagerImpl pendingHandshake) {
      pendingHandshake.cancel();
    }
    super.close();
  }

  @Override
  public int sendPacket(Packet packet) throws IOException {
    handshakeManager.handleSSLHandshakeStatus();
    int original = packet.position();
    sendBuffer(packet.getRawBuffer());

    int sent = packet.position() - original;
    logger.log(ServerLogMessages.SSL_SENT, sent);
    return sent;
  }

  @Override
  public int readPacket(Packet packet) throws IOException {
    if (!handshakeManager.handleSSLHandshakeStatus()) {
      int len;
      if(handshakeManager.getHandshakeBufferIn().hasRemaining()){
        packet.put(new Packet(handshakeManager.getHandshakeBufferIn()));
        len = packet.position();
      }
      else {
        len = readBuffer(packet.getRawBuffer());
      }
      logger.log(ServerLogMessages.SSL_READ, len);
      return len;
    }
    return 0;
  }

  @Override
  public boolean hasBufferedReadData() {
    ByteBuffer handshakeBuffer = handshakeManager.getHandshakeBufferIn();
    boolean handshakeData = handshakeManager instanceof SSLHandshakeManagerFinished
        ? handshakeBuffer.hasRemaining()
        : handshakeBuffer.position() > 0;
    return handshakeData || encryptedIn.position() > 0 || (acceptsCleanTransportEof() && sslEngine.isInboundDone());
  }

  boolean hasPendingEncryptedOutput() {
    return encryptedOut.position() != 0;
  }

  int flushPendingEncryptedOutput() throws IOException {
    return flushEncryptedOut();
  }

  void registerHandshakeSelection() {
    int selection = SelectionKey.OP_READ;
    if (hasPendingEncryptedOutput()) {
      selection |= SelectionKey.OP_WRITE;
    }
    selector.register(socketChannel, selection, handshakeManager);
  }

  SSLEngineResult unwrapPendingHandshakeData(ByteBuffer applicationIn) throws IOException {
    encryptedIn.flip();
    SSLEngineResult result = handleSSLEngineResult(sslEngine.unwrap(encryptedIn, applicationIn));
    if (encryptedIn.hasRemaining()) {
      encryptedIn.compact();
    } else {
      encryptedIn.clear();
    }
    return result;
  }

  @Override
  protected int sendBuffer(ByteBuffer applicationOutBuffer) throws IOException {
    int len = flushEncryptedOut();

    if (encryptedOut.position() != 0) {
      logger.log(ServerLogMessages.SSL_SEND_ENCRYPTED, len);
      return len;
    }

    SSLEngineResult result;
    do {
      int applicationPosition = applicationOutBuffer.position();
      int encryptedPosition = encryptedOut.position();

      result = handleSSLEngineResult(sslEngine.wrap(applicationOutBuffer, encryptedOut));
      len += flushEncryptedOut();
      if (encryptedOut.position() != 0) {
        break;
      }

      boolean noApplicationProgress = applicationOutBuffer.position() == applicationPosition;
      boolean noEncryptedProgress = encryptedOut.position() == encryptedPosition;
      boolean noEngineProgress = result.bytesConsumed() == 0 && result.bytesProduced() == 0;

      if (noApplicationProgress && noEncryptedProgress && noEngineProgress) {
        break;
      }

    } while (result.getStatus() == Status.BUFFER_OVERFLOW);
    logger.log(ServerLogMessages.SSL_SEND_ENCRYPTED, len);

    return len;
  }
  private int flushEncryptedOut() throws IOException {
    int len = 0;
    if (encryptedOut.position() != 0) {
      encryptedOut.flip();
      while (encryptedOut.hasRemaining()) {
        int sent = super.sendBuffer(encryptedOut);
        if (sent <= 0) {
          break;
        }
        len += sent;
      }
      if (encryptedOut.hasRemaining()) {
        encryptedOut.compact();
      } else {
        encryptedOut.clear();
      }
    }
    return len;
  }

  @Override
  protected int readBuffer(ByteBuffer applicationIn) throws IOException {
    if (acceptsCleanTransportEof() && sslEngine.isInboundDone()) {
      return -1;
    }
    int initialPosition = applicationIn.position();
    int response = super.readBuffer(encryptedIn);
    logger.log(ServerLogMessages.SSL_READ_ENCRYPTED, response, encryptedIn.position(), encryptedIn.limit());
    if (response > 0 || encryptedIn.position() != 0) {
      if (encryptedIn.limit() == encryptedIn.capacity()) {
        encryptedIn.flip();
        response = encryptedIn.limit();
      }
      logger.log(ServerLogMessages.SSL_READ_ENCRYPTED, response, encryptedIn.position(), encryptedIn.limit());
      SSLEngineResult result;
      do {
        int beforeIn = encryptedIn.position();
        int beforeOut = applicationIn.position();

        result = sslEngine.unwrap(encryptedIn, applicationIn);
        if (result.getStatus() == Status.CLOSED && acceptsCleanTransportEof()) {
          encryptedIn.compact();
          int produced = applicationIn.position() - initialPosition;
          return produced > 0 ? produced : -1;
        }
        handleSSLEngineResult(result);

        if (result.getStatus() == Status.BUFFER_UNDERFLOW) {
          encryptedIn.compact();
          if (!encryptedIn.hasRemaining()) {
            // The inbound buffer is full yet the engine still needs more bytes to
            // decode a record: we can neither read more (no space) nor make
            // progress. Left alone this spins the reader at 100% CPU and the
            // socket never drains. Tear the endpoint down instead - a reconnect
            // re-handshakes with a fresh buffer.
            throw new IOException("SSL inbound buffer full on BUFFER_UNDERFLOW; record exceeds "
                + encryptedIn.capacity() + " byte buffer, closing endpoint");
          }
          return response;
        }

        if (result.getStatus() == Status.BUFFER_OVERFLOW) {
          if (applicationIn.position() > 0) {
            break; // hand back what has been decoded; the caller drains it and reads again
          }
          // Not even one record fits in an empty buffer, so it can never be decoded: nothing
          // leaves encryptedIn, the socket stops draining and the peer stalls. Fail loudly.
          throw new IOException("SSL read buffer of " + applicationIn.capacity()
              + " bytes cannot hold a TLS record of up to "
              + sslEngine.getSession().getApplicationBufferSize() + " bytes, closing endpoint");
        }

        SSLEngineResult.HandshakeStatus hs = result.getHandshakeStatus();
        if (hs == SSLEngineResult.HandshakeStatus.NEED_TASK) {
          // After the handshake the manager is SSLHandshakeManagerFinished, which drives
          // nothing, so a task requested later (e.g. by a TLS 1.3 key update) would never
          // run. Run it here and retry the unwrap.
          if (!runDelegatedTasks()) {
            break; // nothing to run, do not spin on an unchanged status
          }
          continue;
        }
        if (hs == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
          break; // needs an outbound record, driven by the write path
        }

        boolean noProgress = encryptedIn.position() == beforeIn && applicationIn.position() == beforeOut;
        if (noProgress) {
          break; // avoid spin
        }
      } while (encryptedIn.hasRemaining() && applicationIn.hasRemaining());

      if (encryptedIn.position() == encryptedIn.limit()) {
        encryptedIn.clear();
      } else {
        encryptedIn.compact();
      }
    }
    return response;
  }

  /**
   * Runs any tasks the engine has delegated, as the handshake manager does during negotiation.
   *
   * @return true if at least one task was run, false if the engine had none pending
   */
  private boolean runDelegatedTasks() {
    Runnable runnable;
    boolean ranTask = false;
    while ((runnable = sslEngine.getDelegatedTask()) != null) {
      runnable.run();
      ranTask = true;
    }
    return ranTask;
  }

  private SSLEngineResult handleSSLEngineResult(SSLEngineResult result) throws IOException {
    if (result.getStatus() == Status.CLOSED) {
      throw new IOException("Session closed");
    }

    if (result.getStatus() != SSLEngineResult.Status.OK) {
      logger.log(ServerLogMessages.SSL_ENGINE_RESULT, result.getStatus());
    }
    return result;
  }

  @Override
  public Principal getEndPointPrincipal() {
    if (sslEngine.getNeedClientAuth() || sslEngine.getWantClientAuth()) {
      try {
        return sslEngine.getSession().getPeerPrincipal();
      } catch (SSLPeerUnverifiedException e) {
        logger.log(ServerLogMessages.SSL_ENGINE_CLIENT_AUTH);
      }
    }
    return null;
  }

  @Override
  public String getProtocol() {
    return "ssl";
  }

  @Override
  public boolean isSSL() {
    return true;
  }

  @Override
  protected Logger createLogger() {
    return LoggerFactory.getLogger(SSLEndPoint.class.getName() + "_" + getId());
  }

}
