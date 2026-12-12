package com.waytoearth.ops;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.OffsetDateTime;
import java.util.List;

/** 응답 모양은 incident-hub의 연결 규약(docs/service-api.md)을 따른다. */
public final class OpsResponses {

    private static final String PENDING_REASON = "처리 대기 중인 건이 있음";

    private OpsResponses() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Affected(String status, String reason, Integer count, List<String> ids, String checkedAt) {
        static Affected of(List<Long> ids) {
            return new Affected("OK", null, ids.size(), ids.stream().map(String::valueOf).toList(), now());
        }

        static Affected unknown() {
            return new Affected("UNKNOWN", PENDING_REASON, null, null, now());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Verify(String status, String reason, Integer remaining, String checkedAt) {
        static Verify of(int remaining) {
            return new Verify("OK", null, remaining, now());
        }

        static Verify unknown() {
            return new Verify("UNKNOWN", PENDING_REASON, null, now());
        }
    }

    public record Recover(String status, boolean dryRun, int count, List<String> ids, String checkedAt) {
        static Recover of(boolean dryRun, List<Long> ids) {
            return new Recover("OK", dryRun, ids.size(), ids.stream().map(String::valueOf).toList(), now());
        }
    }

    private static String now() {
        return OffsetDateTime.now().toString();
    }
}
