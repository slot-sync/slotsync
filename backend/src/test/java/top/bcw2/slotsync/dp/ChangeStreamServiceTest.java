package top.bcw2.slotsync.dp;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChangeStreamServiceTest {

    @Test
    void coalescesRapidWritesIntoAtMostTenFrames() throws Exception {
        CidChecker cidChecker = mock(CidChecker.class);
        when(cidChecker.exists(anyString(), anyString())).thenReturn(true);
        ChangeStreamService service = new ChangeStreamService(new ObjectMapper(), cidChecker);
        RecordingSink sink = new RecordingSink();
        service.subscribeWithSink("u", "c", sink);

        for (int i = 1; i <= 20; i++) {
            service.onMessage(message("u", "c", "upsert", "s1", i), null);
        }
        Thread.sleep(300);

        long changes = sink.events.stream().filter(event -> event.startsWith("change:")).count();
        assertTrue(changes <= 10, "expected <= 10 change frames, got " + changes);
        assertTrue(sink.events.stream().anyMatch(event -> event.contains("\"version\":20")),
                "last frame must carry the final version");
    }

    @Test
    void otherUsersCidIsIsolated() throws Exception {
        CidChecker cidChecker = mock(CidChecker.class);
        when(cidChecker.exists(anyString(), anyString())).thenReturn(true);
        ChangeStreamService service = new ChangeStreamService(new ObjectMapper(), cidChecker);
        RecordingSink sink = new RecordingSink();
        service.subscribeWithSink("u", "c", sink);

        service.onMessage(message("other", "c", "upsert", "s1", 5), null);
        Thread.sleep(200);

        assertTrue(sink.events.stream().noneMatch(event -> event.startsWith("change:")));
    }

    @Test
    void emitsFatalAndCompletesWhenCidIsGone() {
        CidChecker cidChecker = mock(CidChecker.class);
        when(cidChecker.exists(anyString(), anyString())).thenReturn(false);
        ChangeStreamService service = new ChangeStreamService(new ObjectMapper(), cidChecker);
        RecordingSink sink = new RecordingSink();
        service.subscribeWithSink("u", "c", sink);

        service.heartbeat();

        assertTrue(sink.events.stream()
                .anyMatch(event -> event.startsWith("fatal:") && event.contains("cid_deleted")));
        assertTrue(sink.events.contains("complete"));
    }

    @Test
    void removingOldStreamKeepsNewStreamRegisteredForSameCid() throws Exception {
        CidChecker cidChecker = mock(CidChecker.class);
        when(cidChecker.exists(anyString(), anyString())).thenReturn(true);
        ChangeStreamService service = new ChangeStreamService(new ObjectMapper(), cidChecker);
        RecordingSink firstSink = new RecordingSink();
        RecordingSink secondSink = new RecordingSink();

        ChangeStreamService.Stream first = service.subscribeWithSink("u", "c", firstSink);
        service.subscribeWithSink("u", "c", secondSink);
        service.remove(first);

        service.onMessage(message("u", "c", "upsert", "s1", 7), null);
        Thread.sleep(200);

        assertTrue(firstSink.events.stream().noneMatch(event -> event.startsWith("change:")));
        assertTrue(secondSink.events.stream()
                .anyMatch(event -> event.startsWith("change:") && event.contains("\"version\":7")));
    }

    @Test
    void escapesSpecialCharactersInSidPayload() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        CidChecker cidChecker = mock(CidChecker.class);
        when(cidChecker.exists(anyString(), anyString())).thenReturn(true);
        ChangeStreamService service = new ChangeStreamService(mapper, cidChecker);
        RecordingSink sink = new RecordingSink();
        service.subscribeWithSink("u", "c", sink);

        String sid = "slot\"with\\special";
        String json = mapper.writeValueAsString(new ChangeEvent("u", "c", "upsert", sid, 3L, 2L));
        service.onMessage(new DefaultMessage(
                "slotsync:change-events".getBytes(StandardCharsets.UTF_8),
                json.getBytes(StandardCharsets.UTF_8)), null);
        Thread.sleep(200);

        String frame = sink.events.stream()
                .filter(event -> event.startsWith("change:"))
                .findFirst()
                .orElseThrow();
        JsonNode parsed = mapper.readTree(frame.substring("change:".length()));
        assertEquals("upsert", parsed.get("op").asString());
        assertEquals(sid, parsed.get("sid").asString());
        assertEquals(3L, parsed.get("version").asLong());
        assertEquals(2L, parsed.get("incarnation").asLong());
    }

    @Test
    void heartbeatSurvivesCidCheckerFailureAndProcessesOtherStreams() {
        CidChecker cidChecker = mock(CidChecker.class);
        when(cidChecker.exists("u1", "c1")).thenThrow(new RuntimeException("transient db error"));
        when(cidChecker.exists("u2", "c2")).thenReturn(false);
        ChangeStreamService service = new ChangeStreamService(new ObjectMapper(), cidChecker);
        RecordingSink firstSink = new RecordingSink();
        RecordingSink secondSink = new RecordingSink();
        service.subscribeWithSink("u1", "c1", firstSink);
        service.subscribeWithSink("u2", "c2", secondSink);

        service.heartbeat();

        assertTrue(secondSink.events.stream()
                .anyMatch(event -> event.startsWith("fatal:") && event.contains("cid_deleted")));
        assertTrue(secondSink.events.contains("complete"));
    }

    @Test
    void failedSinkIsRemovedDuringFlush() throws Exception {
        CidChecker cidChecker = mock(CidChecker.class);
        when(cidChecker.exists(anyString(), anyString())).thenReturn(true);
        ChangeStreamService service = new ChangeStreamService(new ObjectMapper(), cidChecker);
        AtomicBoolean failed = new AtomicBoolean(false);
        List<String> events = new CopyOnWriteArrayList<>();
        ChangeStreamService.FrameSink failingSink = new ChangeStreamService.FrameSink() {
            @Override
            public void event(String name, String data) {
                events.add(name + ":" + data);
                if ("change".equals(name)) {
                    failed.set(true);
                }
            }

            @Override
            public void ping() {
                events.add("ping");
            }

            @Override
            public void complete() {
                events.add("complete");
            }

            @Override
            public boolean failed() {
                return failed.get();
            }
        };
        service.subscribeWithSink("u", "c", failingSink);

        service.onMessage(message("u", "c", "upsert", "s1", 1), null);
        Thread.sleep(200);
        service.onMessage(message("u", "c", "upsert", "s1", 2), null);
        Thread.sleep(200);

        long changeCount = events.stream().filter(e -> e.startsWith("change:")).count();
        assertEquals(1, changeCount, "stream should have been removed after first failed flush");
    }

    @Test
    void controllerDisablesProxyBufferingForSseResponses() {
        CidChecker cidChecker = mock(CidChecker.class);
        when(cidChecker.exists("u", "c1")).thenReturn(true);
        ChangeStreamService service = new ChangeStreamService(new ObjectMapper(), cidChecker);
        ChangeStreamController controller = new ChangeStreamController(service, cidChecker);
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken("u", "", List.of()));
        try {
            ResponseEntity<SseEmitter> response = controller.subscribe("c1");
            assertEquals(200, response.getStatusCode().value());
            assertEquals("no", response.getHeaders().getFirst("X-Accel-Buffering"));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static DefaultMessage message(String user, String cid, String op, String sid, long version) {
        String json = "{\"userId\":\"" + user + "\",\"cid\":\"" + cid + "\",\"op\":\"" + op
                + "\",\"sid\":\"" + sid + "\",\"version\":" + version + "}";
        return new DefaultMessage("slotsync:change-events".getBytes(StandardCharsets.UTF_8),
                json.getBytes(StandardCharsets.UTF_8));
    }

    private static final class RecordingSink implements ChangeStreamService.FrameSink {

        private final List<String> events = new CopyOnWriteArrayList<>();

        @Override
        public void event(String name, String data) {
            this.events.add(name + ":" + data);
        }

        @Override
        public void ping() {
            this.events.add("ping");
        }

        @Override
        public void complete() {
            this.events.add("complete");
        }

        @Override
        public boolean failed() {
            return false;
        }
    }
}
