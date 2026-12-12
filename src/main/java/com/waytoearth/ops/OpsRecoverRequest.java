package com.waytoearth.ops;

import java.util.List;

public record OpsRecoverRequest(String type, Conditions conditions, List<String> ids,
                                Boolean dryRun, String requestId) {

    public record Conditions(String from, String to) {
    }
}
