package com.waytoearth.service.running.route;

/** 경로 인코딩·디코딩 실패(형식 위반, 손상, 상한 초과). */
public class RouteCodecException extends RuntimeException {
    public RouteCodecException(String message) {
        super(message);
    }

    public RouteCodecException(String message, Throwable cause) {
        super(message, cause);
    }
}
