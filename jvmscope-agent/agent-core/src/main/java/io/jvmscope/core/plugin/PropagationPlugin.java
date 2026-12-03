package io.jvmscope.core.plugin;

/** JDK task boundaries may already be loaded even at premain. */
public interface PropagationPlugin extends Plugin {}
