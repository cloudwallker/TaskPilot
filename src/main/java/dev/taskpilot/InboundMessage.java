package dev.taskpilot;

/** Immutable message envelope from the channel adapter. */
public record InboundMessage(ActorSession session, String text) {}
