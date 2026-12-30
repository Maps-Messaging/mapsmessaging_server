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

package io.mapsmessaging.network.protocol;

import io.mapsmessaging.analytics.Analyser;
import io.mapsmessaging.analytics.AnalyserFactory;
import io.mapsmessaging.api.*;
import io.mapsmessaging.api.features.ClientAcknowledgement;
import io.mapsmessaging.api.features.DestinationMode;
import io.mapsmessaging.api.features.QualityOfService;
import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.api.transformers.InterServerTransformation;
import io.mapsmessaging.api.transformers.ParsedMessage;
import io.mapsmessaging.dto.rest.analytics.StatisticsConfigDTO;
import io.mapsmessaging.dto.rest.config.protocol.ProtocolConfigDTO;
import io.mapsmessaging.dto.rest.protocol.ProtocolInformationDTO;
import io.mapsmessaging.engine.destination.subscription.SubscriptionContext;
import io.mapsmessaging.engine.destination.subscription.set.DestinationSet;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.ProtocolClientConnection;
import io.mapsmessaging.network.admin.ProtocolJMX;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.io.ServerPacket;
import io.mapsmessaging.network.io.Timeoutable;
import io.mapsmessaging.network.io.impl.SelectorCallback;
import io.mapsmessaging.network.io.impl.SelectorTask;
import io.mapsmessaging.network.protocol.transformation.ProtocolMessageTransformation;
import io.mapsmessaging.selector.operators.ParserExecutor;
import io.mapsmessaging.utilities.filtering.NamespaceFilter;
import io.mapsmessaging.utilities.filtering.NamespaceFilters;
import lombok.Getter;
import lombok.NonNull;
import lombok.Setter;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.security.auth.Subject;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

public abstract class Protocol implements SelectorCallback, MessageListener, Timeoutable {
  protected final EndPoint endPoint;
  protected SelectorTask selectorTask;
  private final java.util.concurrent.atomic.AtomicBoolean establishmentStarted = new java.util.concurrent.atomic.AtomicBoolean();
  private final java.util.concurrent.atomic.AtomicBoolean establishmentPending = new java.util.concurrent.atomic.AtomicBoolean();
  private final java.util.concurrent.atomic.AtomicBoolean establishmentResumptionQueued = new java.util.concurrent.atomic.AtomicBoolean();

  @Getter
  protected final Map<String, InterServerTransformation> destinationTransformerMap;
  @Getter
  protected final Map<String, String> topicNameMapping;

  @Getter
  protected final Map<String, Analyser> topicNameAnalyserMap;

  @Getter
  protected final Map<String, StatisticsConfigDTO> resourceNameAnalyserMap;


  @Getter
  @Setter
  private NamespaceFilters namespaceFilters;


  @Getter
  protected final Map<String, ParserExecutor> parserLookup;
  protected final ProtocolJMX mbean;

  @Getter
  private boolean connected;

  @Setter
  @Getter
  protected long keepAlive;
  private boolean completed;

  @Setter
  @Getter
  protected ProtocolMessageTransformation protocolMessageTransformation;

  @Getter
  protected final ProtocolConfigDTO protocolConfig;

  protected Protocol(@NonNull @NotNull EndPoint endPoint, @NotNull @NonNull ProtocolConfigDTO protocolConfig) {
    this.endPoint = endPoint;
    this.protocolConfig = protocolConfig;
    mbean = new ProtocolJMX(endPoint.getJMXTypePath(), this);
    connected = false;
    completed = false;
    destinationTransformerMap = new ConcurrentHashMap<>();
    parserLookup = new ConcurrentHashMap<>();
    topicNameMapping = new ConcurrentHashMap<>();
    topicNameAnalyserMap = new ConcurrentHashMap<>();
    resourceNameAnalyserMap = new ConcurrentHashMap<>();
    endPoint.setBoundProtocol(this);
  }

  protected Protocol(@NonNull @NotNull EndPoint endPoint, @NonNull @NotNull SocketAddress socketAddress, @NotNull @NonNull ProtocolConfigDTO protocolConfig) {
    this.endPoint = endPoint;
    this.protocolConfig = protocolConfig;
    String endPointName = socketAddress.toString();
    endPointName = endPointName.replace(":", "_");
    List<String> jmsList = new ArrayList<>(endPoint.getJMXTypePath());
    jmsList.add("remoteEndPoint=" + endPointName);

    mbean = new ProtocolJMX(jmsList, this);
    connected = false;
    completed = false;
    destinationTransformerMap = new ConcurrentHashMap<>();
    parserLookup = new ConcurrentHashMap<>();
    topicNameMapping = new ConcurrentHashMap<>();
    topicNameAnalyserMap = new ConcurrentHashMap<>();
    resourceNameAnalyserMap = new ConcurrentHashMap<>();
    endPoint.setBoundProtocol(this);
  }

  protected final SelectorTask createSelectorTask(boolean udp) {
    selectorTask = new SelectorTask(this, endPoint.getConfig().getEndPointConfig(), udp);
    return selectorTask;
  }

  public void registerRead() throws IOException {
    if (selectorTask != null) selectorTask.register(java.nio.channels.SelectionKey.OP_READ);
  }

  public final void suspendReadUntilEstablished() throws IOException {
    if (establishmentStarted.compareAndSet(false, true)) {
      establishmentPending.set(true);
      selectorTask.suspendReads();
    }
  }

  public final boolean isEstablishmentPending() {
    return establishmentPending.get();
  }

  public final void establishmentComplete() {
    if (establishmentPending.get() && establishmentResumptionQueued.compareAndSet(false, true)) {
      selectorTask.resumeReadsOnSelector(() -> establishmentPending.set(false));
    }
  }

  public abstract Subject getSubject();

  public void setSession(Session session){
    throw new RuntimeException("Not implemented");
  }

  public void completedConnection() {
    if (!completed) {
      completed = true;
      endPoint.completedConnection();
    }
  }

  @Override
  public void close() throws IOException {
    if (mbean != null) {
      mbean.close();
    }
    endPoint.close();
  }

  public ParserExecutor getParser(String resource){
    return parserLookup.get(resource);
  }

  /** True when a client protocol needs no further handshake before connection establishment. */
  public boolean isTransportReady() {
    return false;
  }

  /** Protocols with EOF-delimited messages may opt in to receiving a clean transport EOF. */
  public boolean acceptsTransportEof() {
    return false;
  }

  public void connect(String sessionId, String username, String password) throws IOException {}

  public void setTopicMapping(String resource, String mappedResource) {
    topicNameMapping.put(resource, mappedResource);
  }

  @SuppressWarnings("java:S1172") // Keep the shared protocol subscription signature; implementations use QoS and link properties.
  public void subscribeRemote(
      @NonNull @NotNull String resource,
      @NonNull @NotNull String mappedResource,
      @NonNull @NotNull QualityOfService qualityOfService,
      @Nullable ParserExecutor parser,
      @Nullable InterServerTransformation transformer,
      @Nullable StatisticsConfigDTO statistics,
      @Nullable Map<String, Object> linkProperties) throws IOException {

    topicNameMapping.put(resource, mappedResource);
    if (transformer != null) {
      destinationTransformerMap.put(mappedResource, transformer);
    }
    if(parser != null){
      parserLookup.put(resource, parser);
    }
    if(statistics != null) {
      resourceNameAnalyserMap.put(resource, statistics);
    }
  }

  @SuppressWarnings("java:S1172") // Keep the shared protocol subscription signature; implementations use selector, QoS and link properties.
  public void subscribeLocal(
      @NonNull @NotNull String resource,
      @NonNull @NotNull String mappedResource,
      @NonNull @NotNull QualityOfService qualityOfService,
      @Nullable String selector,
      @Nullable InterServerTransformation transformer,
      @Nullable NamespaceFilters namespaceFilters,
      @Nullable StatisticsConfigDTO statistics,
      @Nullable Map<String, Object> linkProperties)
      throws IOException {
    if(namespaceFilters != null) {
      if (this.namespaceFilters == null) {
        this.namespaceFilters = namespaceFilters;
      }
      else{
        this.namespaceFilters.addAll(namespaceFilters.getAllFilters());
      }
    }
    topicNameMapping.put(resource, mappedResource);
    if (transformer != null) {
      destinationTransformerMap.put(resource, transformer);
    }
    if(statistics != null) {
      resourceNameAnalyserMap.put(resource, statistics);
    }
  }

  @Override
  public EndPoint getEndPoint() {
    return endPoint;
  }

  public void receivedMessage() {
    endPoint.getEndPointStatus().incrementReceivedMessages();
    EndPoint.totalReceived.increment();
  }

  public void sentMessage() {
    endPoint.getEndPointStatus().incrementSentMessages();
    EndPoint.totalSent.increment();
  }

  public void sendKeepAlive() {
    // by default, we don't do anything. A protocol that needs to do something can override this function
  }

  protected ParsedMessage parseOutboundMessage(MessageEvent messageEvent){
    SubscriptionContext subInfo = messageEvent.getSubscription().getContext();
    return parseOutboundMessage(messageEvent, subInfo);
  }

  protected ParsedMessage parseOutboundMessage(MessageEvent messageEvent, SubscriptionContext subInfo) {
    if (subInfo == null) {
      if (messageEvent.getCompletionTask() != null) {
        messageEvent.getCompletionTask().run();
      }
      return null;
    }
    String destinationName = messageEvent.getDestinationName();
    ParsedMessage parsedMessage = new ParsedMessage(destinationName, messageEvent.getMessage());
    if(messageEvent.getDestinationName().startsWith("$schema")){
      return parsedMessage;
    }

    parsedMessage = processInterServerTransformations(messageEvent.getDestinationName(), parsedMessage );
    if (parsedMessage != null) {
      parsedMessage = processMessageAnalyser(parsedMessage, subInfo);
    }
    if(parsedMessage == null){
      if(messageEvent.getCompletionTask() != null){
        messageEvent.getCompletionTask().run();
      }
      return null;
    }
    processTransformation(parsedMessage);
    if(topicNameMapping != null){
      processDestinationNameLookup(parsedMessage);
    }
    return parsedMessage;
  }

  public ParsedMessage parseInboundMessage(String destinationName, Message message){
    String mappedDestinationName = mapInboundDestinationName(destinationName);
    ParsedMessage parsedMessage = new ParsedMessage(mappedDestinationName, message);
    parsedMessage = processInterServerTransformations(mappedDestinationName, parsedMessage );
    if(parsedMessage == null){
      return null;
    }
    processInTransformation(parsedMessage);
    return parsedMessage;
  }

  protected ParsedMessage processInterServerTransformations(String source, ParsedMessage parsedMessage) {
    InterServerTransformation interServerTransformation = destinationTransformerMap.get(parsedMessage.getDestinationName());
    if (interServerTransformation != null) {
      return interServerTransformation.transform(source, parsedMessage);
    }
    return parsedMessage;
  }


  private void processDestinationNameLookup(ParsedMessage parsedMessage) {
    String destinationName = parsedMessage.getDestinationName();

    String mappedDestinationName = topicNameMapping.get(destinationName);
    if (mappedDestinationName != null) {
      parsedMessage.setDestinationName(mappedDestinationName);
      return;
    }

    for (String key : topicNameMapping.keySet()) {
      if (matchesTopicFilter(key, destinationName)) {
        String mappedPrefix = topicNameMapping.get(key);
        String sourcePrefix = getSourcePrefixBeforeWildcard(key);

        if (destinationName.startsWith(sourcePrefix)) {
          destinationName = mappedPrefix + destinationName.substring(sourcePrefix.length());
          break;
        }
      }
    }

    parsedMessage.setDestinationName(destinationName);
  }

  private boolean matchesTopicFilter(String filter, String topicName) {
    String[] filterLevels = filter.split("/");
    String[] topicLevels = topicName.split("/");
    for (int level = 0; level < filterLevels.length; level++) {
      String filterLevel = filterLevels[level];
      if ("#".equals(filterLevel)) {
        return level == filterLevels.length - 1;
      }
      if (level >= topicLevels.length) {
        return false;
      }
      if (!"+".equals(filterLevel) && !filterLevel.equals(topicLevels[level])) {
        return false;
      }
    }
    return filterLevels.length == topicLevels.length;
  }

  private String getSourcePrefixBeforeWildcard(String filter) {
    int hashIndex = filter.indexOf("#");
    int plusIndex = filter.indexOf("+");
    int wildcardIndex = -1;
    if (hashIndex >= 0 && plusIndex >= 0) {
      wildcardIndex = Math.min(hashIndex, plusIndex);
    }
    else if (hashIndex >= 0) {
      wildcardIndex = hashIndex;
    }
    else if (plusIndex >= 0) {
      wildcardIndex = plusIndex;
    }
    if (wildcardIndex < 0) {
      return filter;
    }
    return filter.substring(0, wildcardIndex);
  }

  private void processTransformation(ParsedMessage parsedMessage){
    if (protocolMessageTransformation != null) {
      parsedMessage.setMessage(protocolMessageTransformation.outgoing(parsedMessage.getMessage(), parsedMessage.getDestinationName()));
    }
  }

  private void processInTransformation(ParsedMessage parsedMessage){
    if (protocolMessageTransformation != null) {
      MessageBuilder messageBuilder = new MessageBuilder(parsedMessage.getMessage());
      protocolMessageTransformation.incoming(messageBuilder);
      parsedMessage.setMessage(messageBuilder.build());
    }
  }

  private ParsedMessage processMessageAnalyser(ParsedMessage parsedMessage, SubscriptionContext subInfo){
    Analyser analyser = topicNameAnalyserMap.get(parsedMessage.getDestinationName());
    if (analyser == null && !resourceNameAnalyserMap.isEmpty()) {
      StatisticsConfigDTO statistics = resourceNameAnalyserMap.get(subInfo.getAlias());
      if(statistics != null){
        analyser = AnalyserFactory.getInstance().getAnalyser(statistics);
        topicNameAnalyserMap.put(parsedMessage.getDestinationName(), analyser);
      }
    }
    Message msg = parsedMessage.getMessage();
    if(analyser != null){
      msg = analyser.ingest(msg);
      if(msg == null){
        return null;
      }
      parsedMessage.setMessage(msg);
    }
    return parsedMessage;
  }


  protected NamespaceFilter filterMessage(MessageEvent messageEvent) throws IOException {
    String destinationName = messageEvent.getDestinationName();
    NamespaceFilters filters = getNamespaceFilters();
    if(filters == null) {
      return null;
    }
    NamespaceFilter namespaceFilter = filters.findMatch(destinationName);
    if(namespaceFilter != null &&
      namespaceFilter.getExecutor() != null &&
      !namespaceFilter.getExecutor().evaluate(messageEvent.getMessage())) {
      if (messageEvent.getCompletionTask() != null) {
        messageEvent.getCompletionTask().run();
      }
      throw new IOException("Failed filter selection");
    }
    return namespaceFilter;
  }

  @Override
  public long getTimeOut() {
    return keepAlive;
  }

  public long getKeepAliveTaskInterval() {
    return keepAlive + 5000L;
  }

  public void setConnected(boolean connected) {
    if (this.connected != connected) {
      this.connected = connected;
      try {
        if (connected) {
          endPoint.getServer().handleNewEndPoint(endPoint);
        } else {
          endPoint.getServer().handleCloseEndPoint(endPoint);
        }
      } catch (IOException ioException) {
        endPoint.getLogger().log(ServerLogMessages.END_POINT_CONNECTION_FAILED, endPoint.getName(), ioException);
        try {
          endPoint.close();
        } catch (IOException e) {
          // we are closing due to an exception, we know we are in an exception state but, we just need to tidy up
        }
      }
    }
  }

  public InterServerTransformation destinationTransformationLookup(String name) {
    InterServerTransformation transformation = destinationTransformerMap.get(name);
    if(transformation == null){
      for(Map.Entry<String, InterServerTransformation> entry:destinationTransformerMap.entrySet()){
        if((entry.getKey().contains("+") || entry.getKey().contains("#"))
            && matchesTopicFilter(entry.getKey(), name)){
          transformation = entry.getValue();
          destinationTransformerMap.put(name, transformation);
          break;
        }
      }
    }
    return transformation;
  }

  protected SubscriptionContextBuilder createSubscriptionContextBuilder(String resource, String selector, QualityOfService qos, int receiveMax) {
    ClientAcknowledgement ackManger = qos.getClientAcknowledgement();
    SubscriptionContextBuilder builder = new SubscriptionContextBuilder(resource, ackManger);
    builder.setAlias(resource);
    builder.setQos(qos);
    builder.setAllowOverlap(true);
    builder.setReceiveMaximum(receiveMax);
    if (selector != null && !selector.isEmpty()) {
      builder.setSelector(selector);
    }
    return builder;
  }

  public abstract ProtocolInformationDTO getInformation();

  protected void updateInformation(ProtocolInformationDTO dto){
    dto.setSessionId(getSessionId());
    dto.setTimeout(getTimeOut());
    dto.setKeepAlive(keepAlive);
    if(protocolMessageTransformation != null){
      dto.setMessageTransformationName(protocolMessageTransformation.getName());
    }
    else{
      dto.setMessageTransformationName("none");
    }
    Map<String, String> tansMap = new LinkedHashMap<>();
    if(destinationTransformerMap != null){
      for(Map.Entry<String, InterServerTransformation> entry : destinationTransformerMap.entrySet()){
        tansMap.put(entry.getKey(), entry.getValue().getName());
      }
    }
    dto.setDestinationTransformationMapping(tansMap);
    Map<String, String> parseMap = new LinkedHashMap<>();
    if(parserLookup != null){
      for(Map.Entry<String, ParserExecutor > entry : parserLookup.entrySet()){
        parseMap.put(entry.getKey(), entry.getValue().toString());
      }
    }
    dto.setSelectorMapping(parseMap);
  }


  protected String scanForName(String destinationName) {
    for (Map.Entry<String, String> entry : topicNameMapping.entrySet()) {
      int index = entry.getKey().indexOf("#");
      if (index > 0) {
        String sub = entry.getKey().substring(0, index);
        if (destinationName.startsWith(sub)) {
          destinationName = entry.getValue() + destinationName.substring(sub.length());
        }
      }
    }
    return destinationName;
  }


  public void sendFrame(ServerPacket request) throws IOException {
    Packet packet = new Packet(ByteBuffer.allocate(100));
    request.packFrame(packet);
    packet.flip();
    endPoint.sendPacket(packet);

  }

  public void unsubscribeLocal(String local) {
    
  }

  public void unsubscribeRemote(String remote) {
  }


  public String parseForLookup(String destinationName) {
    return mapInboundDestinationName(destinationName);
  }

  private String mapInboundDestinationName(String destinationName) {
    Map<String, String> mappings = getTopicNameMapping();
    if (mappings == null) {
      return destinationName;
    }
    String exact = mappings.get(destinationName);
    if (exact != null) {
      return exact.isEmpty() ? destinationName : exact;
    }
    for (Map.Entry<String, String> mapping : mappings.entrySet()) {
      String mapped = mapInboundEntry(destinationName, mapping);
      if (mapped != null) {
        return mapped;
      }
    }
    return destinationName;
  }

  private String mapInboundEntry(String destinationName, Map.Entry<String, String> mapping) {
    String filter = mapping.getKey();
    if (!DestinationSet.matches(filter, destinationName)) {
      return null;
    }
    String local = mapping.getValue();
    if (local.isEmpty() || local.equals(filter)) {
      return destinationName;
    }
    String suffix = inboundSuffix(destinationName, getSourcePrefixBeforeWildcard(filter));
    if (suffix == null) {
      return null;
    }
    return joinInboundDestination(destinationName, local, suffix);
  }

  private String inboundSuffix(String destinationName, String sourcePrefix) {
    if (destinationName.startsWith(sourcePrefix)) {
      return destinationName.substring(sourcePrefix.length());
    }
    if (sourcePrefix.endsWith("/")
        && destinationName.equals(sourcePrefix.substring(0, sourcePrefix.length() - 1))) {
      return "";
    }
    return null;
  }

  private String joinInboundDestination(String destinationName, String local, String suffix) {
    String localPrefix = getSourcePrefixBeforeWildcard(local);
    if (localPrefix.isEmpty()) {
      return destinationName;
    }
    if (!suffix.isEmpty() && !localPrefix.endsWith("/") && !suffix.startsWith("/")) {
      localPrefix += "/";
    }
    if (suffix.isEmpty() && local.endsWith("#") && !destinationName.endsWith("/")) {
      localPrefix = trimTrailingSeparators(localPrefix);
    }
    return (localPrefix + suffix).replaceAll("/{2,}", "/");
  }

  private static String trimTrailingSeparators(String prefix) {
    int suffixStart = prefix.length();
    // Preserve the old regex end anchor's treatment of a final line terminator.
    if (prefix.endsWith("\r\n")) {
      suffixStart -= 2;
    } else if (suffixStart > 0) {
      suffixStart = switch (prefix.charAt(suffixStart - 1)) {
        case '\n', '\r', '\u0085', '\u2028', '\u2029' -> suffixStart - 1;
        default -> suffixStart;
      };
    }
    int end = suffixStart;
    while (end > 0 && prefix.charAt(end - 1) == '/') {
      end--;
    }
    return end == suffixStart ? prefix : prefix.substring(0, end) + prefix.substring(suffixStart);
  }

  protected Session buildSession(String sessionId, int expiry) throws ExecutionException, InterruptedException, TimeoutException {
    SessionContextBuilder scb = new SessionContextBuilder(sessionId, new ProtocolClientConnection(this));
    scb.setResetState(true)
        .setSessionExpiry(expiry)
        .setPersistentSession(false)
        .setReceiveMaximum(10);
    CompletableFuture<Session> sessionFuture = SessionManager.getInstance().createAsync(scb.build(), this);
    return sessionFuture.get(5, TimeUnit.SECONDS);
  }
}
