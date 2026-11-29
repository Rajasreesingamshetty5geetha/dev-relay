package com.devrelay.engine.service;

import com.devrelay.engine.domain.LiveEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.ReactiveRedisMessageListenerContainer;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Publishes execution events to Redis and fans them out to local SSE subscribers. Each channel has one Redis
 * subscription and one multicast sink shared by every subscriber on this instance; both are dropped when the
 * last subscriber leaves.
 */
@Service
public class LiveEventHub {

    private static final Logger log = LoggerFactory.getLogger(LiveEventHub.class);

    public static String executionChannel(UUID executionId) {
        return "devrelay:exec:" + executionId;
    }

    public static String workflowChannel(UUID workflowId) {
        return "devrelay:wf:" + workflowId;
    }

    private static final class Channel {
        final Sinks.Many<LiveEvent> sink = Sinks.many().multicast().directBestEffort();
        final Sinks.Empty<Void> ready = Sinks.empty();
        int subscribers;
        Disposable redis;
    }

    private final ReactiveStringRedisTemplate redis;
    private final ReactiveRedisMessageListenerContainer container;
    private final ObjectMapper mapper;
    private final Map<String, Channel> channels = new HashMap<>();

    public LiveEventHub(ReactiveStringRedisTemplate redis, ReactiveRedisMessageListenerContainer container,
                        ObjectMapper mapper) {
        this.redis = redis;
        this.container = container;
        this.mapper = mapper;
    }

    /** Publishes to the execution and workflow channels. Failures are logged; the event is already stored. */
    public Mono<Void> publish(LiveEvent event) {
        return Mono.defer(() -> {
            String json;
            try {
                json = mapper.writeValueAsString(event);
            } catch (JsonProcessingException e) {
                return Mono.error(e);
            }
            Mono<Long> toExecution = redis.convertAndSend(executionChannel(event.executionId()), json);
            Mono<Long> toWorkflow = event.workflowId() == null
                    ? Mono.empty()
                    : redis.convertAndSend(workflowChannel(event.workflowId()), json);
            return Mono.when(toExecution, toWorkflow);
        }).onErrorResume(e -> {
            log.warn("Could not publish event {} for execution {}: {}", event.id(), event.executionId(), e.toString());
            return Mono.empty();
        });
    }

    /**
     * Live events of one channel. The first element is {@link LiveEvent#READY}, emitted once the Redis
     * subscription is active; events published from then on are delivered.
     */
    public Flux<LiveEvent> subscribe(String channelName) {
        return Flux.defer(() -> {
            Channel channel = acquire(channelName);
            return Flux.merge(channel.sink.asFlux(), channel.ready.asMono().thenReturn(LiveEvent.READY))
                    .doFinally(signal -> release(channelName, channel));
        });
    }

    public int activeChannels() {
        synchronized (channels) {
            return channels.size();
        }
    }

    private Channel acquire(String name) {
        synchronized (channels) {
            Channel channel = channels.get(name);
            if (channel == null) {
                channel = new Channel();
                channels.put(name, channel);
                connect(name, channel);
            }
            channel.subscribers++;
            return channel;
        }
    }

    private void connect(String name, Channel channel) {
        channel.redis = container.receiveLater(ChannelTopic.of(name))
                .doOnNext(messages -> channel.ready.tryEmitEmpty())
                .flatMapMany(messages -> messages)
                .<LiveEvent>handle((message, sink) -> {
                    try {
                        sink.next(mapper.readValue(message.getMessage(), LiveEvent.class));
                    } catch (JsonProcessingException e) {
                        log.warn("Ignoring malformed message on {}", name);
                    }
                })
                .subscribe(
                        channel.sink::tryEmitNext,
                        error -> {
                            log.warn("Redis subscription for {} failed: {}", name, error.toString());
                            channel.sink.tryEmitError(error);
                        });
    }

    private void release(String name, Channel channel) {
        synchronized (channels) {
            channel.subscribers--;
            if (channel.subscribers <= 0 && channels.get(name) == channel) {
                channels.remove(name);
                if (channel.redis != null) {
                    channel.redis.dispose();
                }
                channel.sink.tryEmitComplete();
            }
        }
    }
}
