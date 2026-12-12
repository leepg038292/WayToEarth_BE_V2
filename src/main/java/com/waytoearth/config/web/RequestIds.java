package com.waytoearth.config.web;

import io.sentry.Sentry;
import org.slf4j.MDC;

import java.util.UUID;

/**
 * 요청 하나를 로그와 Sentry에서 따라가기 위한 ID.
 * 요청 스레드에서 만들고, 뒤에서 도는 재처리는 outbox에 저장한 값을 이어받는다.
 */
public final class RequestIds {

    public static final String KEY = "requestId";

    private RequestIds() {
    }

    public static String current() {
        return MDC.get(KEY);
    }

    public static String create() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /** 이 ID로 작업을 실행한다. 끝나면 이전 값으로 되돌린다. ID가 없으면 그대로 실행한다. */
    public static void run(String requestId, Runnable work) {
        if (requestId == null) {
            work.run();
            return;
        }
        String previous = MDC.get(KEY);
        MDC.put(KEY, requestId);
        try {
            Sentry.withScope(scope -> {
                scope.setTag(KEY, requestId);
                work.run();
            });
        } finally {
            if (previous == null) {
                MDC.remove(KEY);
            } else {
                MDC.put(KEY, previous);
            }
        }
    }
}
