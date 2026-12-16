package com.example.vtlab.web;

import com.example.vtlab.config.LabProperties;
import com.example.vtlab.db.DbWork;
import com.example.vtlab.pinning.BlockingPin;
import com.example.vtlab.pinning.PinningMode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DbController {

    private final DbWork dbWork;
    private final BlockingPin pinning;
    private final LabProperties properties;

    public DbController(DbWork dbWork, BlockingPin pinning, LabProperties properties) {
        this.dbWork = dbWork;
        this.pinning = pinning;
        this.properties = properties;
    }

    @GetMapping("/lab/db")
    DbResponse db(
            @RequestParam(name = "delayMs", required = false) Integer delayMs,
            @RequestParam(name = "pinning", required = false) String pinningMode) {
        int delay = RequestChecks.delayMs(delayMs, properties.db());
        PinningMode mode = RequestChecks.pinningMode(pinningMode, properties.pinning().mode());
        String note = pinning.call(mode, () -> dbWork.readProbe(delay));
        return new DbResponse(note, delay, mode.wireName(), ThreadInfo.current());
    }
}
