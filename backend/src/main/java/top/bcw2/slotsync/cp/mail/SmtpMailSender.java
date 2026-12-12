package top.bcw2.slotsync.cp.mail;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/// 最小 SMTP 客户端：EHLO → 可选 STARTTLS → 可选 AUTH PLAIN → MAIL/RCPT/DATA。
///
/// 为什么手写而不是引 spring-boot-starter-mail：本期只需要「能发出去」，用一个
/// 依赖换回一个自动配置对象池，不划算；而且这里没有连接复用、没有重试、没有队列——
/// 发信失败直接抛 {@link MailDeliveryException}，由调用方转成 503，语义一目了然。
///
/// 收件人地址只来自本站账号，仍做 CR/LF 剔除以防头注入。
public class SmtpMailSender implements MailSender {

    private static final int CONNECT_TIMEOUT_MILLIS = 10_000;

    private static final int READ_TIMEOUT_MILLIS = 10_000;

    private static final int MAX_LINE_LENGTH = 76;

    private final MailProperties properties;

    private final MailOutbox outbox;

    public SmtpMailSender(MailProperties properties, MailOutbox outbox) {
        this.properties = properties;
        this.outbox = outbox;
    }

    @Override
    public void send(MailMessage message) {
        String from = address(properties.getFrom());
        String to = singleLine(message.to());
        String subject = singleLine(message.subject());
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(properties.getSmtpHost(), properties.getSmtpPort()),
                    CONNECT_TIMEOUT_MILLIS);
            socket.setSoTimeout(READ_TIMEOUT_MILLIS);
            Conversation conversation = new Conversation(socket);
            conversation.expect(220);
            conversation.ehlo();
            if (properties.isStarttls()) {
                conversation.command("STARTTLS", 220);
                conversation.upgradeToTls();
                conversation.ehlo();
            }
            if (!properties.getSmtpUsername().isBlank()) {
                String credentials = Base64.getEncoder().encodeToString(
                        ("\0" + properties.getSmtpUsername() + "\0" + properties.getSmtpPassword())
                                .getBytes(StandardCharsets.UTF_8));
                conversation.command("AUTH PLAIN " + credentials, 235);
            }
            conversation.command("MAIL FROM:<" + from + ">", 250);
            conversation.command("RCPT TO:<" + to + ">", 250);
            conversation.command("DATA", 354);
            conversation.writeBody(payload(from, to, subject, message.text()));
            conversation.command("QUIT", 221);
        } catch (IOException ex) {
            throw new MailDeliveryException("SMTP delivery failed: " + ex.getMessage(), ex);
        }
        outbox.record(message);
    }

    /// `SlotSync <no-reply@example.com>` → `no-reply@example.com`；裸地址原样返回。
    static String address(String header) {
        String value = singleLine(header == null ? "" : header);
        int open = value.lastIndexOf('<');
        int close = value.lastIndexOf('>');
        if (open >= 0 && close > open) {
            return value.substring(open + 1, close).trim();
        }
        return value.trim();
    }

    static String singleLine(String value) {
        return value.replace('\r', ' ').replace('\n', ' ').trim();
    }

    /// RFC 5322 报文：日期、From/To、RFC 2047 编码的主题、base64 正文。
    static String payload(String from, String to, String subject, String text) {
        StringBuilder builder = new StringBuilder();
        builder.append("Date: ").append(DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now()))
                .append("\r\n");
        builder.append("From: ").append(singleLine(from)).append("\r\n");
        builder.append("To: ").append(to).append("\r\n");
        builder.append("Subject: =?UTF-8?B?")
                .append(Base64.getEncoder().encodeToString(subject.getBytes(StandardCharsets.UTF_8)))
                .append("?=\r\n");
        builder.append("MIME-Version: 1.0\r\n");
        builder.append("Content-Type: text/plain; charset=UTF-8\r\n");
        builder.append("Content-Transfer-Encoding: base64\r\n");
        builder.append("\r\n");
        builder.append(wrap(Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8))));
        return builder.toString();
    }

    private static String wrap(String base64) {
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < base64.length(); index += MAX_LINE_LENGTH) {
            builder.append(base64, index, Math.min(base64.length(), index + MAX_LINE_LENGTH)).append("\r\n");
        }
        return builder.toString();
    }

    /// 一次 SMTP 会话的行协议：编号校验 + 点填充（body 里以 `.` 开头的行要写成 `..`）。
    static final class Conversation {

        private Socket socket;

        private BufferedReader reader;

        private BufferedWriter writer;

        Conversation(Socket socket) throws IOException {
            this.socket = socket;
            reset();
        }

        private void reset() throws IOException {
            reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII));
        }

        void ehlo() throws IOException {
            command("EHLO slotsync", 250);
        }

        void command(String command, int expected) throws IOException {
            writer.write(command);
            writer.write("\r\n");
            writer.flush();
            expect(expected);
        }

        void expect(int expected) throws IOException {
            String line;
            do {
                line = reader.readLine();
                if (line == null) {
                    throw new IOException("SMTP connection closed while waiting for " + expected);
                }
            } while (isContinuation(line));
            if (!line.startsWith(Integer.toString(expected))) {
                throw new IOException("SMTP expected " + expected + " but got: " + line);
            }
        }

        private static boolean isContinuation(String line) {
            return line.length() > 3 && line.charAt(3) == '-';
        }

        void writeBody(String payload) throws IOException {
            for (String line : payload.split("\r\n", -1)) {
                writer.write(line.startsWith(".") ? "." + line : line);
                writer.write("\r\n");
            }
            if (!payload.endsWith("\r\n")) {
                // split 已补齐空行，此处不会走到；保留以防调用方传入非 CRLF 结尾。
                writer.write("\r\n");
            }
            writer.write(".\r\n");
            writer.flush();
            expect(250);
        }

        void upgradeToTls() throws IOException {
            SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(socket, socket.getInetAddress().getHostAddress(), socket.getPort(), true);
            ssl.startHandshake();
            socket = ssl;
            reset();
        }
    }
}