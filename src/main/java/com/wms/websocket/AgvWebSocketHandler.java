package com.wms.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AGV 实时推送 WebSocket 通道（/ws/agv）
 * 向前端广播三类消息：agv（设备状态/位置）、task（任务状态）、alert（告警）
 *
 * <p>阶段 P2-2：每个会话一个有界队列（{@value #SESSION_QUEUE_CAP} 条）+ 独立发送线程。
 * tick 线程只做 offer，绝不阻塞；客户端"连着但不读"导致积压超过容量时，
 * 直接以 {@link CloseStatus#SESSION_NOT_RELIABLE} 关闭该会话并计入 {@code droppedSessions}。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgvWebSocketHandler extends TextWebSocketHandler {

    /** 单条消息发送时间上限：超过即视为慢客户端（阶段 9.5） */
    private static final int SEND_TIME_LIMIT_MS = 2000;
    /** 单连接最大待发缓冲：写不出去的消息堆到这里，超限关闭连接（阶段 9.5） */
    private static final int SEND_BUFFER_SIZE = 512 * 1024;
    /** 阶段 P2-2：每会话待发消息上限；1 Hz 广播下约等于 64s 积压 */
    public static final int SESSION_QUEUE_CAP = 64;

    /** 在线连接（线程安全）：sessionId → 发送上下文 */
    private final Map<String, Conn> sessions = new ConcurrentHashMap<>();
    /** 因积压超限被服务端关闭的会话数 */
    private final AtomicLong droppedSessions = new AtomicLong();
    /** 注入 Spring 配置好的 ObjectMapper（含 JavaTimeModule，可序列化 LocalDateTime） */
    private final ObjectMapper objectMapper;

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        // 阶段 9.5：包一层 ConcurrentWebSocketSessionDecorator——慢客户端写入超过 2s
        // 或缓冲超过 512KB 时抛 SessionLimitExceededException，避免占住发送线程。
        WebSocketSession decorated =
                new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, SEND_BUFFER_SIZE);
        Conn conn = new Conn(decorated);
        sessions.put(session.getId(), conn);
        Thread sender = new Thread(() -> pump(session.getId(), conn),
                "agv-ws-send-" + session.getId());
        sender.setDaemon(true);
        conn.sender = sender;
        sender.start();
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        drop(session.getId());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        drop(session.getId());
    }

    /** 广播消息：{ "type": "agv|task|alert", "data": {...} } */
    public void broadcast(String type, Object data) {
        if (sessions.isEmpty()) {
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(Map.of("type", type, "data", data));
        } catch (Exception e) {
            log.warn("AGV WS 消息序列化失败，已跳过：{}", e.getMessage());
            return;
        }
        sendRaw(json);
    }

    /**
     * 发送一条已序列化好的消息（由 {@code AgvPublisher} 的发送线程调用）。
     *
     * <p>只入队，不写 socket：写操作在每会话自己的发送线程里进行。
     * 队列满（客户端长期不读）时立即关闭该会话，保证 tick 线程不被拖慢。
     */
    public void sendRaw(String json) {
        if (sessions.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Conn> entry : sessions.entrySet()) {
            String id = entry.getKey();
            Conn conn = entry.getValue();
            if (conn.closed || !conn.session.isOpen()) {
                drop(id);
                continue;
            }
            if (!conn.queue.offer(json)) {
                log.warn("AGV WS 慢客户端已关闭：session={}，待发消息积压达上限 {} 条", id, SESSION_QUEUE_CAP);
                droppedSessions.incrementAndGet();
                drop(id);
            }
        }
    }

    /** 单会话发送循环：逐条取队列消息写 socket，异常即关闭并移除 */
    private void pump(String id, Conn conn) {
        try {
            while (!conn.closed) {
                String json = conn.queue.poll(500, TimeUnit.MILLISECONDS);
                if (json == null) {
                    continue;
                }
                try {
                    synchronized (conn.session) {
                        conn.session.sendMessage(new TextMessage(json));
                    }
                } catch (Exception e) {
                    // IOException / IllegalStateException / SessionLimitExceededException
                    log.debug("AGV WS 发送失败，关闭会话 session={}：{}", id, e.getMessage());
                    drop(id);
                    return;
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /** 关闭并移除会话，同时中断其发送线程 */
    private void drop(String id) {
        Conn conn = sessions.remove(id);
        if (conn == null) {
            return;
        }
        conn.closed = true;
        closeQuietly(conn.session);
        Thread sender = conn.sender;
        if (sender != null) {
            sender.interrupt();
        }
    }

    /** 关闭连接并忽略异常（连接可能已经半关闭） */
    private void closeQuietly(WebSocketSession session) {
        try {
            session.close(CloseStatus.SESSION_NOT_RELIABLE);
        } catch (Exception ignored) {
            // 已关闭/已断开，无需处理
        }
    }

    /** 当前在线连接数 */
    public int onlineCount() {
        return sessions.size();
    }

    /** 因积压超限被服务端关闭的会话总数 */
    public long droppedSessions() {
        return droppedSessions.get();
    }

    /** 会话发送上下文：装饰后的会话 + 有界队列 + 发送线程 */
    private static final class Conn {
        private final WebSocketSession session;
        private final BlockingQueue<String> queue = new ArrayBlockingQueue<>(SESSION_QUEUE_CAP);
        private volatile boolean closed;
        private Thread sender;

        private Conn(WebSocketSession session) {
            this.session = session;
        }
    }
}
