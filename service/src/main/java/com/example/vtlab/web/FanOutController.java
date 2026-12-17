package com.example.vtlab.web;

import com.example.vtlab.config.LabProperties;
import com.example.vtlab.fanout.CallResult;
import com.example.vtlab.fanout.ExecutorFanOut;
import com.example.vtlab.fanout.FanOutResponse;
import com.example.vtlab.fanout.StructuredFanOut;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class FanOutController {

    private final ExecutorFanOut executorFanOut;
    private final StructuredFanOut structuredFanOut;
    private final LabProperties properties;

    public FanOutController(
            ExecutorFanOut executorFanOut, StructuredFanOut structuredFanOut, LabProperties properties) {
        this.executorFanOut = executorFanOut;
        this.structuredFanOut = structuredFanOut;
        this.properties = properties;
    }

    @GetMapping("/lab/fanout")
    ResponseEntity<FanOutResponse> fanout(
            @RequestParam(name = "n", defaultValue = "4") int n,
            @RequestParam(name = "delayMs", required = false) Integer delayMs,
            @RequestParam(name = "strategy", defaultValue = "executor") String strategy) {
        int count = RequestChecks.fanOutCount(n, properties.fanout().maxCalls());
        int delay = RequestChecks.httpDelayMs(delayMs, properties.db(), properties.downstream().readTimeout());
        String selected = RequestChecks.fanOutStrategy(strategy);
        List<CallResult> calls = selected.equals(StructuredFanOut.NAME)
                ? structuredFanOut.callAll(count, delay)
                : executorFanOut.callAll(count, delay);
        int failures = (int) calls.stream().filter(call -> call.status() != 200).count();
        FanOutResponse body = new FanOutResponse(selected, ThreadInfo.current(), count, failures, calls);
        if (failures == 0) {
            return ResponseEntity.ok(body);
        }
        return ResponseEntity.status(502).body(body);
    }
}
