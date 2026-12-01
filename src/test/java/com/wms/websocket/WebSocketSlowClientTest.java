package com.wms.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P2-2：每会话有界队列的慢客户端保护。
 *
 * <p>发送改为"tick 线程只入队、每会话独立线程写 socket"后：
 * <ul>
 *   <li>写 socket 抛异常 → 会话被摘除并关闭，sendRaw 本身不抛；</li>
 *   <li>客户端不读导致积压超过 {@link AgvWebSocketHandler#SESSION_QUEUE_CAP} 条 → 直接关闭并计入 droppedSessions。</li>
 * </ul>
 */
class WebSocketSlowClientTest {

    /** 轮询等待条件成立，最多 5s（异步发送线程需要时间） */
    private static void await(java.util.function.BooleanSupplier cond, String message) {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertTrue(cond.getAsBoolean(), message);
    }

    @Test
    void brokenSessionIsDroppedWithoutThrowing() {
        WebSocketSession raw = mock(WebSocketSession.class);
        when(raw.getId()).thenReturn("broken-1");
        when(raw.isOpen()).thenReturn(true);
        try {
            doAnswer(inv -> {
                throw new IllegalStateException(
                        "Message will not be sent because the WebSocket session has been closed");
            }).when(raw).sendMessage(any(TextMessage.class));
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        AgvWebSocketHandler handler = new AgvWebSocketHandler(new ObjectMapper());
        handler.afterConnectionEstablished(raw);
        assertEquals(1, handler.onlineCount());

        assertDoesNotThrow(() -> handler.sendRaw("{\"type\":\"agv\",\"data\":{}}"));
        await(() -> handler.onlineCount() == 0, "发送失败的会话应从在线集合摘除");
    }

    @Test
    void sessionIsClosedWhenQueueOverflows() {
        WebSocketSession raw = mock(WebSocketSession.class);
        when(raw.getId()).thenReturn("stuck-1");
        when(raw.isOpen()).thenReturn(true);
        CountDownLatch blocking = new CountDownLatch(1);
        try {
            // 第一条消息就让发送线程卡住，后续消息全部堆在队列里
            doAnswer(inv -> {
                blocking.await(10, TimeUnit.SECONDS);
                return null;
            }).when(raw).sendMessage(any(TextMessage.class));
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        AgvWebSocketHandler handler = new AgvWebSocketHandler(new ObjectMapper());
        handler.afterConnectionEstablished(raw);

        // 1 条被发送线程取走，其余 64 条填满队列，第 66 条触发关闭
        int total = AgvWebSocketHandler.SESSION_QUEUE_CAP + 2;
        for (int i = 0; i < total; i++) {
            handler.sendRaw("{\"type\":\"agv\",\"n\":" + i + "}");
        }

        await(() -> handler.onlineCount() == 0, "队列满后会话应被服务端关闭");
        assertEquals(1, handler.droppedSessions(), "应计一次积压关闭");
        blocking.countDown();
        try {
            verify(raw).close(CloseStatus.SESSION_NOT_RELIABLE);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
