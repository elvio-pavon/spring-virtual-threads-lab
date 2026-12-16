package com.example.vtlab.fanout;

import com.example.vtlab.web.ThreadInfo;

public record CallResult(int index, ThreadInfo worker, int status, String body) {
}
