package top.bcw2.slotsync.dp;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.DefaultMessage;

import tools.jackson.databind.ObjectMapper;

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
