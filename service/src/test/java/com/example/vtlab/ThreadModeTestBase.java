package com.example.vtlab;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.vtlab.fanout.FanOutResponse;
import com.example.vtlab.support.LabTestSupport;
import com.example.vtlab.web.DbResponse;
import com.example.vtlab.web.HttpResponse;
import com.example.vtlab.web.ModeResponse;
import com.example.vtlab.web.PinningResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

abstract class ThreadModeTestBase extends LabTestSupport {

    @Autowired
    TestRestTemplate rest;

    abstract boolean virtualRequests();

    @Test
    void modeEndpointReportsTheProfile() {
        ModeResponse mode = rest.getForObject("/lab/mode", ModeResponse.class);
        assertThat(mode).isNotNull();
        assertThat(mode.virtualThreadsEnabled()).isEqualTo(virtualRequests());
        assertThat(mode.requestThread().virtual()).isEqualTo(virtualRequests());
        assertThat(mode.hikariMaximumPoolSize()).isPositive();
        assertThat(mode.pinningMode()).isEqualTo("none");
        if (virtualRequests()) {
            assertThat(mode.requestThread().virtual()).isTrue();
        } else {
            assertThat(mode.requestThread().name()).contains("http-nio");
        }
    }

    @Test
    void dbEndpointServesTheProbeOnTheRequestThread() {
        ResponseEntity<DbResponse> response = rest.getForEntity("/lab/db?delayMs=0", DbResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        DbResponse body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.note()).isEqualTo("ok");
        assertThat(body.delayMs()).isZero();
        assertThat(body.pinning()).isEqualTo("none");
        assertThat(body.thread().virtual()).isEqualTo(virtualRequests());
    }

    @Test
    void httpEndpointCallsDownstreamOnTheRequestThread() {
        ResponseEntity<HttpResponse> response = rest.getForEntity("/lab/http?delayMs=0", HttpResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        HttpResponse body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.downstreamStatus()).isEqualTo(200);
        assertThat(body.body()).contains("ok");
        assertThat(body.thread().virtual()).isEqualTo(virtualRequests());
    }

    @Test
    void executorFanOutUsesTheModePool() {
        FanOutResponse body = fanOut("executor");
        assertThat(body.strategy()).isEqualTo("executor");
        assertThat(body.caller().virtual()).isEqualTo(virtualRequests());
        assertThat(body.failures()).isZero();
        assertThat(body.calls()).hasSize(4);
        if (virtualRequests()) {
            assertThat(body.calls()).allSatisfy(call -> {
                assertThat(call.worker().virtual()).isTrue();
                assertThat(call.worker().name()).startsWith("fanout-vt-");
                assertThat(call.status()).isEqualTo(200);
            });
        } else {
            assertThat(body.calls()).allSatisfy(call -> {
                assertThat(call.worker().virtual()).isFalse();
                assertThat(call.worker().name()).startsWith("fanout-");
                assertThat(call.worker().name()).doesNotStartWith("fanout-vt-");
                assertThat(call.worker().name()).doesNotStartWith("fanout-sc-");
                assertThat(call.status()).isEqualTo(200);
            });
        }
        assertThat(body.calls()).extracting(call -> call.worker().id()).doesNotHaveDuplicates();
    }

    @Test
    void structuredFanOutForksVirtualThreads() {
        FanOutResponse body = fanOut("structured");
        assertThat(body.strategy()).isEqualTo("structured");
        assertThat(body.caller().virtual()).isEqualTo(virtualRequests());
        assertThat(body.calls()).hasSize(4).allSatisfy(call -> {
            assertThat(call.worker().virtual()).isTrue();
            assertThat(call.worker().name()).startsWith("fanout-sc-");
            assertThat(call.status()).isEqualTo(200);
            assertThat(call.body()).contains("ok");
        });
        assertThat(body.calls()).extracting(call -> call.worker().id()).doesNotHaveDuplicates();
    }

    @Test
    void pinningModesRun() {
        for (String mode : new String[] {"synchronized", "reentrant-lock", "native"}) {
            ResponseEntity<PinningResponse> response =
                    rest.getForEntity("/lab/pinning?delayMs=0&mode=" + mode, PinningResponse.class);
            assertThat(response.getStatusCode()).as(mode).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).isNotNull();
            assertThat(response.getBody().mode()).isEqualTo(mode);
            assertThat(response.getBody().thread().virtual()).isEqualTo(virtualRequests());
        }
    }

    @Test
    void rejectsOutOfRangeInputs() {
        assertThat(rest.getForEntity("/lab/db?delayMs=-1", String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/lab/fanout?n=0", String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/lab/fanout?strategy=nope", String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/lab/pinning?mode=bogus", String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private FanOutResponse fanOut(String strategy) {
        ResponseEntity<FanOutResponse> response =
                rest.getForEntity("/lab/fanout?n=4&delayMs=0&strategy=" + strategy, FanOutResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        return response.getBody();
    }
}
