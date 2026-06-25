package com.example.mingagent.controller;

import com.example.mingagent.model.ReadingRequest;
import com.example.mingagent.model.ReadingResponse;
import com.example.mingagent.service.MingAgentService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final MingAgentService mingAgentService;

    public AgentController(MingAgentService mingAgentService) {
        this.mingAgentService = mingAgentService;
    }

    @PostMapping("/reading")
    public ReadingResponse reading(@Valid @RequestBody ReadingRequest request) {
        return mingAgentService.reading(request);
    }
}
