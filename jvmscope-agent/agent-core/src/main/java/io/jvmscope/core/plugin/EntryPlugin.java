package io.jvmscope.core.plugin;

import io.jvmscope.proto.v1.AgentConfig;
import io.jvmscope.proto.v1.RequestRecord;

public interface EntryPlugin extends Plugin {
    String method(Object request);
    String uri(Object request);
    String route(Object request);
    boolean excluded(Object request, AgentConfig config);
    Object wrap(Object request, AgentConfig config);
    int status(Object response);
    void details(RequestRecord.Builder record, Object request, AgentConfig config);
}
