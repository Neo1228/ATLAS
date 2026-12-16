package com.atlas.application.controller.settlement;

import com.atlas.application.dto.response.EventDeadLetterHttpResponse;
import com.atlas.application.service.EventDeadLetterOperatorService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 이벤트 DLQ 운영자 조회·replay(ADR-0185). {@code atlas.event-dlq.operator.enabled=true}인 JVM에서만 열리고 운영자
 * Basic 자격 증명으로만 접근한다. 조회·replay는 DLQ record를 삭제하지 않으며 최대 batch 크기로 제한한다.
 */
@RestController
@RequestMapping("/api/internal/event-dlq")
@ConditionalOnProperty(name = "atlas.event-dlq.operator.enabled", havingValue = "true")
public class EventDeadLetterOperatorController {
    private final EventDeadLetterOperatorService service;

    public EventDeadLetterOperatorController(EventDeadLetterOperatorService service) {
        this.service = service;
    }

    @GetMapping("/{topic}/records")
    public EventDeadLetterHttpResponse.Page inspect(@PathVariable String topic,
            @RequestParam(required = false) Integer limit) {
        return service.inspect(topic, limit);
    }

    @PostMapping("/{topic}/replay")
    public EventDeadLetterHttpResponse.Replay replay(@PathVariable String topic,
            @RequestParam(required = false) Integer limit) {
        return service.replay(topic, limit);
    }
}
