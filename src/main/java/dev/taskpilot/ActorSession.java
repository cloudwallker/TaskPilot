package dev.taskpilot;

/** Bound by the host, never supplied as model arguments. */
public record ActorSession(String actor, String channel, String conversation, boolean group) {}
