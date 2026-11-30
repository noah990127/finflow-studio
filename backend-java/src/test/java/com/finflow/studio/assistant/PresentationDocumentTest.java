package com.finflow.studio.assistant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class PresentationDocumentTest {
    @Test void rejectsInvalidTasksAndAcceptsRealHierarchy() {
        PresentationDocument.validate(Map.of("type","tasks","tasks",List.of(Map.of("id","root","title","项目"),Map.of("id","child","title","任务","parentId","root","progress",30))));
        for (var tasks : List.of(
                List.of(Map.of("id","a","title","A","parentId","missing")),
                List.of(Map.of("id","a","title","A","parentId","a")),
                List.of(Map.of("id","a","title","A","progress",101)),
                List.of(Map.of("id","a","title","A","start","2026-02-30")),
                List.of(Map.of("id","a","title","A","start","2026-12-02","end","2026-12-01")),
                List.of(Map.of("id","a","title","A"),Map.of("id","a","title","B"))))
            assertThatThrownBy(()->PresentationDocument.validate(Map.of("type","tasks","tasks",tasks))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void rejectsMismatchedChartDataBeforeSavingArtifact() {
        var chart=Map.of("kind","bar","labels",List.of("A","B"),"series",List.of(Map.of("name","进度","values",List.of(10,80))));
        PresentationDocument.validate(Map.of("type","chart","chart",chart));
        assertThatThrownBy(()->PresentationDocument.validate(Map.of("type","chart","chart",Map.of("kind","bar","labels",List.of("A"),"series",List.of(Map.of("name","进度","values",List.of(10,80))))))).isInstanceOf(IllegalArgumentException.class);
    }
}
