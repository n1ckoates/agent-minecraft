package com.nickoates.agentminecraft.preview;

public record WorldView(
        double x,
        double y,
        double z,
        double yaw,
        double pitch,
        int width,
        int height,
        double fov,
        int samples,
        boolean night,
        double brightness,
        boolean fullbright,
        double distance) {}
