#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")"
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
javac -d "$classes" src/test/java/AgentSmoke.java
agent=target/jvmscope-agent/jvmscope-agent.jar
unset JVMSCOPE_ENABLED JVMSCOPE_SERVER JVMSCOPE_APP JVMSCOPE_TOKEN
java "-javaagent:$agent" -cp "$classes" AgentSmoke missing
args='server=127.0.0.1:1;app=smoke;token=unused'
java "-javaagent:$agent=$args" -cp "$classes" AgentSmoke true
JVMSCOPE_ENABLED=false java "-javaagent:$agent=$args;enabled=true" -cp "$classes" AgentSmoke false
