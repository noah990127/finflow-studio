package com.finflow.studio.assistant;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import java.util.*;

class WorkConversationRouterTest {
    private final WorkConversationRouter router=new WorkConversationRouter(null,null,new ObjectMapper());
    @Test void acceptsOnlyExplicitBoundedDecisions() {
        assertThat(router.parse("{\"intent\":\"ANSWER\",\"reply\":\"结果如下\",\"input\":\"\"}").intent()).isEqualTo("ANSWER");
        assertThat(router.parse("```json\n{\"intent\":\"RUN\",\"reply\":\"准备处理\",\"input\":\"input\"}\n```").input()).isEqualTo("input");
        for(var text:List.of("{}","not json","{\"intent\":\"DELETE\",\"reply\":\"x\",\"input\":\"x\"}","{\"intent\":\"RUN\",\"reply\":\"x\",\"input\":\"\"}","{\"intent\":\"ANSWER\",\"reply\":\"x\",\"input\":\"execute\"}","{\"intent\":\"ANSWER\",\"reply\":\"x\",\"input\":\"\",\"tools\":[]}"))
            assertThatThrownBy(()->router.parse(text)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void structuredRunInputRemainsDataAndDoesNotChangeAuthorization() {
        var decision=router.parse("{\"intent\":\"RUN\",\"reply\":\"准备处理\",\"input\":{\"task_id\":\"T22\",\"progress\":30}}");
        assertThat(decision.input()).isEqualTo("{\"task_id\":\"T22\",\"progress\":30}");
        assertThatThrownBy(()->router.parse("{\"intent\":\"ANSWER\",\"reply\":\"说明\",\"input\":{}}")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void validatesPresentationContractsWithoutChangingLegacyDefinitions() {
        var step=new FixedWorkDefinition.Step("summary","Summary","PROMPT","summarize","result.md",List.of(new FixedWorkDefinition.Input("input","file",null,null)));
        var legacy=new FixedWorkDefinition("Work",List.of(step),Map.of()); legacy.validate(); assertThat(legacy.results()).isEmpty();
        new FixedWorkDefinition("Work",List.of(step),Map.of(),List.of(),List.of(new FixedWorkDefinition.Result("summary","Report","PER_RUN"))).validate();
        assertThatThrownBy(()->new FixedWorkDefinition("Work",List.of(step),Map.of(),List.of(),List.of(new FixedWorkDefinition.Result("missing","Report","CURRENT"))).validate()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new FixedWorkDefinition("Work",List.of(step),Map.of(),List.of(),List.of(new FixedWorkDefinition.Result("summary","Report","UNKNOWN"))).validate()).isInstanceOf(IllegalArgumentException.class);
    }
}
