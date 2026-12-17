package com.example.vtlab;

import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.threads.virtual.enabled=false",
            "server.tomcat.threads.max=8",
            "lab.fanout.platform-pool-size=4"
        })
class PlatformModeIT extends ThreadModeTestBase {

    @Override
    boolean virtualRequests() {
        return false;
    }
}
