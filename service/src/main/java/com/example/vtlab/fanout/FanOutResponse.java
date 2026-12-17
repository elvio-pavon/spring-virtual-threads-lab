package com.example.vtlab.fanout;

import com.example.vtlab.web.ThreadInfo;
import java.util.List;

public record FanOutResponse(
        String strategy,
        ThreadInfo caller,
        int requested,
        int failures,
        List<CallResult> calls
) {
}
