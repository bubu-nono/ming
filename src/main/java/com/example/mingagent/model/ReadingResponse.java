package com.example.mingagent.model;

import com.fasterxml.jackson.databind.JsonNode;

public record ReadingResponse(
        JsonNode chart,
        JsonNode reading
) {
}
