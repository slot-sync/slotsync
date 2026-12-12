package top.bcw2.slotsync.cp.mail;

import java.util.ArrayDeque;
import java.util.Deque;

import org.springframework.stereotype.Component;

/// 已发送邮件的进程内副本，供测试断言「谁收到了什么链接」。
///
/// 生产模式下它只保留最近 100 封（没有读取接口，不会泄漏到 HTTP 表面）；
/// 测试模式下把上限调大，就能覆盖整场用例。
@Component
public class MailOutbox {

    private static final int DEFAULT_CAPACITY = 100;

    private final Deque<MailMessage> messages = new ArrayDeque<>();

    private int capacity = DEFAULT_CAPACITY;

    public synchronized void record(MailMessage message) {
        messages.addLast(message);
        while (messages.size() > capacity) {
            messages.removeFirst();
        }
    }

    /// 最近一封发给该地址的邮件；没有则 null。
    public synchronized MailMessage lastTo(String address) {
        String target = address.trim().toLowerCase(java.util.Locale.ROOT);
        var iterator = messages.descendingIterator();
        while (iterator.hasNext()) {
            MailMessage message = iterator.next();
            if (message.to().trim().toLowerCase(java.util.Locale.ROOT).equals(target)) {
                return message;
            }
        }
        return null;
    }

    public synchronized MailMessage last() {
        return messages.peekLast();
    }

    public synchronized int size() {
        return messages.size();
    }

    public synchronized void clear() {
        messages.clear();
    }

    public synchronized void setCapacity(int capacity) {
        this.capacity = Math.max(1, capacity);
    }
}
