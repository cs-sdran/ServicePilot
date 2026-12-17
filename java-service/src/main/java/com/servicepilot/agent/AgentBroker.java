package com.servicepilot.agent;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.servicepilot.web.AgentTelemetry;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@Profile("mysql & agent-http & agent-mq")
class AgentBroker {
    private static final Logger log = LoggerFactory.getLogger(AgentBroker.class);
    private static final String EXCHANGE = "servicepilot.agent.v1";
    private static final String COMMANDS = "servicepilot.agent.commands.v1";
    private static final String EVENTS = "servicepilot.agent.events.v1";
    private static final String EVENT_KEY = "agent.task.event.v1";
    private final ConnectionFactory factory = new ConnectionFactory();
    private final AtomicBoolean returned = new AtomicBoolean();
    private final AgentTaskMapper tasks;
    private final AgentEventService events;
    private final ObjectMapper json;
    private Connection connection;
    private Channel channel;

    AgentBroker(AgentTaskMapper tasks, AgentEventService events, ObjectMapper json,
                @Value("${servicepilot.agent.amqp-url}") String brokerUrl) throws Exception {
        this.tasks = tasks;
        this.events = events;
        this.json = json;
        factory.setUri(brokerUrl);
        factory.setConnectionTimeout(3000);
        factory.setRequestedHeartbeat(30);
        factory.setAutomaticRecoveryEnabled(false);
    }

    @Scheduled(fixedDelayString = "${servicepilot.agent.poll-ms:500}")
    synchronized void tick() {
        try {
            connect();
            for (var command : tasks.dueCommands()) {
                publish(command);
            }
            for (int i = 0; i < 16 && consumeEvent(); i++) {
                // Limit a poll so publishing can continue under event load.
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            disconnect();
        } catch (IOException | TimeoutException | com.rabbitmq.client.ShutdownSignalException failure) {
            if (connection != null) {
                log.warn("Agent broker connection interrupted: {}", failure.getClass().getSimpleName());
            }
            disconnect();
        } catch (DataAccessException failure) {
            log.warn("Agent polling database unavailable: {}", failure.getClass().getSimpleName());
            disconnect();
        }
    }

    private void connect() throws IOException, TimeoutException {
        if (channel != null && channel.isOpen()) {
            return;
        }
        disconnect();
        connection = factory.newConnection("servicepilot-java-agent");
        channel = connection.createChannel();
        channel.exchangeDeclare(EXCHANGE, "direct", true);
        declareQueue(COMMANDS, "agent.task.start.v1", true);
        channel.queueBind(COMMANDS, EXCHANGE, "agent.task.resume.v1");
        declareQueue(EVENTS, EVENT_KEY, false);
        channel.confirmSelect();
        channel.addReturnListener(message -> returned.set(true));
    }

    private void declareQueue(String name, String routingKey, boolean singleConsumer) throws IOException {
        String dead = name + ".dead";
        channel.queueDeclare(dead, true, false, false, Map.of());
        channel.queueDeclare(name, true, false, false, Map.of(
                "x-queue-type", "quorum", "x-delivery-limit", 5,
                "x-dead-letter-exchange", "", "x-dead-letter-routing-key", dead,
                "x-delayed-retry-type", "failed", "x-delayed-retry-min", 1000, "x-delayed-retry-max", 5000,
                "x-single-active-consumer", singleConsumer));
        channel.queueBind(name, EXCHANGE, routingKey);
    }

    private void publish(AgentTaskMapper.Command command) throws IOException, InterruptedException, TimeoutException {
        int attempt = command.attemptCount() + 1;
        if (tasks.claim(command.id(), command.attemptCount()) == 0) {
            return;
        }
        if (attempt > 5) {
            events.exhaustDispatch(command, attempt);
            log.warn("Agent command exhausted publishing attempts: taskId={}", command.taskId());
            return;
        }

        var properties = new AMQP.BasicProperties.Builder().contentType("application/json").deliveryMode(2)
                .messageId(command.id()).type(command.routingKey()).correlationId(command.taskId()).build();
        byte[] body = json.writeValueAsBytes(Map.of(
                "schemaVersion", 1, "messageId", command.id(), "type", command.routingKey(), "taskId", command.taskId(),
                "traceId", command.traceparent().substring(3, 35), "traceparent", command.traceparent(),
                "occurredAt", command.createdAt().toInstant(ZoneOffset.UTC).toString(), "payload", json.readTree(command.payloadJson())));
        returned.set(false);
        try (var trace = AgentTelemetry.span("agent.command.publish", SpanKind.PRODUCER, command.traceparent())) {
            trace.span().setAttribute("servicepilot.task_id", command.taskId());
            trace.span().setAttribute("servicepilot.dispatch_attempt", attempt);
            try {
                channel.basicPublish(EXCHANGE, command.routingKey(), true, properties, body);
                if (!channel.waitForConfirms(5000) || returned.get()) {
                    throw new IOException("Agent command did not reach a queue");
                }
            } catch (IOException | TimeoutException | InterruptedException | com.rabbitmq.client.ShutdownSignalException failure) {
                trace.span().setStatus(StatusCode.ERROR);
                trace.span().setAttribute("error.type", failure.getClass().getSimpleName());
                throw failure;
            }
        } catch (IOException | TimeoutException | com.rabbitmq.client.ShutdownSignalException failure) {
            if (attempt >= 5) {
                events.exhaustDispatch(command, attempt);
            } else {
                tasks.markPublishFailed(command.id(), attempt, "PENDING", 1 << attempt);
            }
            log.warn("Agent command confirmation failed: taskId={} attempt={}", command.taskId(), attempt);
            throw failure;
        }
        tasks.markPublished(command.id(), attempt);
    }

    private boolean consumeEvent() throws IOException {
        var delivery = channel.basicGet(EVENTS, false);
        if (delivery == null) {
            return false;
        }
        long tag = delivery.getEnvelope().getDeliveryTag();
        AgentEventService.Disposition disposition;
        AgentEvent event;
        try {
            event = AgentEvent.parse(json, delivery.getBody(), delivery.getProps().getMessageId());
            AgentEvent.require(event.taskId().equals(delivery.getProps().getCorrelationId())
                    && EVENT_KEY.equals(delivery.getProps().getType()));
            try (var trace = AgentTelemetry.span("agent.event.project", SpanKind.CONSUMER, event.traceparent())) {
                trace.span().setAttribute("servicepilot.task_id", event.taskId());
                trace.span().setAttribute("servicepilot.event_sequence", event.sequence());
                try {
                    disposition = events.receive(event);
                    trace.span().setAttribute("servicepilot.disposition", disposition.name());
                } catch (RuntimeException failure) {
                    trace.span().setStatus(StatusCode.ERROR);
                    trace.span().setAttribute("error.type", failure.getClass().getSimpleName());
                    throw failure;
                }
            }
        } catch (IllegalArgumentException | DateTimeException | IOException | DuplicateKeyException | AgentTaskService.Rejected invalid) {
            log.warn("Agent event rejected: {}", invalid.getClass().getSimpleName());
            channel.basicReject(tag, false);
            return true;
        } catch (DataAccessException unavailable) {
            channel.basicReject(tag, true);
            return false;
        }

        if (disposition == AgentEventService.Disposition.RETRY) {
            log.warn("Agent event sequence gap: taskId={} traceId={} sequence={}", event.taskId(), event.traceId(), event.sequence());
            channel.basicReject(tag, true);
        } else {
            channel.basicAck(tag, false);
        }
        return true;
    }

    @PreDestroy
    synchronized void disconnect() {
        if (connection != null) {
            connection.abort();
            connection = null;
        }
        channel = null;
    }
}
