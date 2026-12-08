package com.atlas.ai.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ShoppingToolExecutorTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void rejectsUnknownToolArgumentBeforeUse() {
        assertThatThrownBy(() -> ShoppingToolExecutor.ToolArguments.parse(MAPPER,
                "{\"query\":\"shoe\",\"buyer_ref\":\"someone-else\"}", Set.of("query")))
                .isInstanceOf(ShoppingToolExecutor.ToolRefusal.class)
                .hasMessage("UNKNOWN_ARGUMENT:buyer_ref");
    }

    @Test
    void acceptsOnlyDeclaredStringArgument() {
        ShoppingToolExecutor.ToolArguments arguments = ShoppingToolExecutor.ToolArguments.parse(MAPPER,
                "{\"query\":\"  running shoe  \"}", Set.of("query"));

        assertThat(arguments.text("query", 100)).isEqualTo("running shoe");
        assertThatThrownBy(() -> arguments.text("missing", 100))
                .isInstanceOf(ShoppingToolExecutor.ToolRefusal.class)
                .hasMessage("INVALID_ARGUMENT:missing");
    }
}
