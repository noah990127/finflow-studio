package com.finflow.studio.assistant;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class EvidenceModelTest {
    static EvidenceModel.Model model(){return new EvidenceModel.Model("evidence-model-v1","试验范围",List.of(
            new EvidenceModel.Fact("F01","RULE","原文金额为10","source_evidence_0","amount\n10","第1-2行")),
            List.of(new EvidenceModel.Node("N01","已知动作一",List.of("F01")),new EvidenceModel.Node("N02","已知动作二",List.of("F01"))),
            List.of(new EvidenceModel.Relation("R01","FLOW","N01","N02","顺序未说明","UNKNOWN",List.of("F01"),"G01")),
            List.of(new EvidenceModel.Gap("G01","两个动作顺序如何？",List.of("F01"),"需要确认顺序","HIGH","负责人","核对规定")),
            List.of(new EvidenceModel.Check("确认顺序",List.of("F01"),List.of("G01"))));}
    @Test void viewsNeverInventUnknownArrowsOrBusinessBlockers(){
        var json=new ObjectMapper();var valid=EvidenceModel.validate(model(),Map.of("source_evidence_0","amount\n10\n"),json);
        var sources=Map.of("source_evidence_0","input.csv · v1");
        var flow=EvidenceModel.render(valid,"FLOW","flow.md",sources);
        var gaps=EvidenceModel.render(valid,"GAPS","gaps.md",sources);
        var report=EvidenceModel.render(valid,"REPORT","report.md",sources);
        assertThat(flow).contains("```mermaid","R01","G01","F01","input.csv · v1").doesNotContain("-->","-.->");
        assertThat(gaps).contains("G01","待确认","不是已证明的业务阻断").doesNotContain("阻断事项 B-");
        assertThat(report).contains("F01","G01","R01","建议核验场景（未执行）");
        assertThatThrownBy(()->EvidenceModel.validate(model(),Map.of("source_evidence_0","amount\n20"),json)).hasMessageContaining("未在实际来源");
        var invalid=new EvidenceModel.Model(valid.schema(),valid.scope(),valid.facts(),valid.nodes(),List.of(new EvidenceModel.Relation("R01","FLOW","N01","N99","错误端点","EXPLICIT",List.of("F01"),"")),valid.uncertainties(),valid.checks());
        assertThatThrownBy(()->EvidenceModel.validate(invalid,Map.of("source_evidence_0","amount\n10"),json)).hasMessageContaining("未知端点");
    }
    @Test void numberedEvidenceIsResolvedByProgramNotCopiedByModel(){
        var json=new ObjectMapper();var value=model();var f=value.facts().getFirst();
        var token=new EvidenceModel.Fact(f.id(),f.kind(),f.text(),f.source(),"@E0001","模型猜测页码");
        var input=new EvidenceModel.Model(value.schema(),value.scope(),List.of(token),value.nodes(),value.relationships(),value.uncertainties(),value.checks());
        var raw=json.writeValueAsString(Map.of("chunks",List.of(Map.of("text","amount\n10","location",Map.of("page",3)))));
        var accepted=EvidenceModel.validate(input,Map.of("source_evidence_0",raw),json);
        assertThat(accepted.facts().getFirst().quote()).isEqualTo("amount\n10");
        assertThat(accepted.facts().getFirst().location()).contains("第 3 页").doesNotContain("模型猜测");
        assertThat(EvidenceModel.catalog(raw,json)).contains("@E0001","amount\n10");
        var fake=new EvidenceModel.Fact(f.id(),f.kind(),f.text(),f.source(),"@E9999","无");
        var invalid=new EvidenceModel.Model(value.schema(),value.scope(),List.of(fake),value.nodes(),value.relationships(),value.uncertainties(),value.checks());
        assertThatThrownBy(()->EvidenceModel.validate(invalid,Map.of("source_evidence_0",raw),json)).hasMessageContaining("编号不存在");
    }
    @Test void missingAdvisoryMetadataDoesNotDiscardSourceBackedModel(){
        var json=new ObjectMapper();var original=model();var g=original.uncertainties().getFirst();var f=original.facts().getFirst();
        var missing=new EvidenceModel.Model(original.schema(),original.scope(),List.of(new EvidenceModel.Fact(f.id(),f.kind(),f.text(),f.source(),f.quote(),null)),original.nodes(),original.relationships(),List.of(new EvidenceModel.Gap(g.id(),g.question(),g.factIds(),null,null,null,null)),original.checks());
        var verified=EvidenceModel.validate(missing,Map.of("source_evidence_0","amount\n10"),json);
        assertThat(verified.uncertainties().getFirst().question()).isEqualTo(g.question());
        assertThat(verified.uncertainties().getFirst().nextStep()).isNotBlank();
        assertThat(verified.facts().getFirst().location()).contains("原文");
    }
    @Test void metadataOnlyRepairRetainsPinnedQuoteInsteadOfInventingEvidence(){
        var json=new ObjectMapper();var sources=Map.of("source_evidence_0","amount\n10");var validated=EvidenceModel.validate(model(),sources,json);
        var f=validated.facts().getFirst();var replacement=new EvidenceModel.Fact(f.id(),"DATA",f.text(),f.source(),"not a source quote","wrong location");
        var finding=new ArtifactQualityGate.Finding("artifact_1","F01分类变更","F01修改类型","BLOCKER","artifact_1:F01","source_evidence_0:@E0001");
        var patch=json.writeValueAsString(Map.of("edits",List.of(Map.of("collection","facts","id",f.id(),"record",replacement))));
        var revised=EvidenceModel.applyPatch(json.writeValueAsString(validated),patch,List.of(finding),sources,json);
        assertThat(revised.facts().getFirst().quote()).isEqualTo(f.quote());assertThat(revised.facts().getFirst().location()).isEqualTo(f.location());
    }
    @Test void modelEditsCannotRewriteUnrelatedAcceptedRecords(){
        var json=new ObjectMapper();var source=Map.of("source_evidence_0","amount\n10");var old=EvidenceModel.validate(model(),source,json);var original=json.writeValueAsString(old);
        var finding=new ArtifactQualityGate.Finding("artifact_1","R01描述含糊","修改R01标签","BLOCKER","R01","amount\n10");
        var relation=new EvidenceModel.Relation("R01","FLOW","N01","N02","两个动作没有明确先后关系","UNKNOWN",List.of("F01"),"G01");
        var patch=json.writeValueAsString(Map.of("edits",List.of(Map.of("collection","relationships","id","R01","record",relation))));
        var revised=EvidenceModel.applyPatch(original,patch,List.of(finding),source,json);
        assertThat(revised.facts()).isEqualTo(old.facts());assertThat(revised.nodes()).isEqualTo(old.nodes());assertThat(revised.uncertainties()).isEqualTo(old.uncertainties());
        assertThat(revised.relationships()).containsExactly(relation);
        var wrong=json.writeValueAsString(Map.of("edits",List.of(Map.of("collection","facts","id","F01","record",new EvidenceModel.Fact("F01","RULE","错误改写","source_evidence_0","@E0001","来源")))));
        assertThatThrownBy(()->EvidenceModel.applyPatch(original,wrong,List.of(finding),source,json)).hasMessageContaining("未被验收意见指出");
        // Unrequested edits must not erase valid targeted changes, and the
        // returned model still passes complete referential/source validation.
        var mixed=json.writeValueAsString(Map.of("edits",List.of(Map.of("collection","relationships","id","R01","record",relation),Map.of("collection","facts","id","F01","record",new EvidenceModel.Fact("F01","RULE","错误改写","source_evidence_0","@E0001","来源")))));
        assertThat(EvidenceModel.applyPatch(original,mixed,List.of(finding),source,json)).isEqualTo(revised);
    }
}
