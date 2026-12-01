package io.jvmscope.core.plugin;

import java.util.List;

/** Providers go in META-INF/services/io.jvmscope.core.plugin.Plugin. */
public interface Plugin {
    String id();
    List<InstrumentationPoint> points();
}
