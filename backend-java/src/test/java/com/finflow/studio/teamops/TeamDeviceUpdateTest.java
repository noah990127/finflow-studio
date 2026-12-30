package com.finflow.studio.teamops;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TeamDeviceUpdateTest {
    private static final Instant NOW=Instant.parse("2026-12-30T08:00:00Z");
    private static final String OFFER="c".repeat(64);
    private static final String INSTALLED="a".repeat(64);

    @Test void legacyStatusAndProgressReportsCannotCreateApproval() {
        var old=new ObjectMapper().readValue("""
                {"view":{"phase":"CHECKING","version":"1","reportedAt":"2026-12-30T08:00:00Z"},"pending":null}
                """,TeamDeviceUpdate.class);
        assertThat(old.consent()).isNull();
        var next=TeamDeviceUpdate.accept(old,Map.of("phase","UNPUBLISHED","installed",INSTALLED,"version","1"),
                OFFER,NOW,NOW);
        assertThat(next.view().offer()).isEqualTo(OFFER);
        assertThat(next.consent()).isNull();
        assertThrows(SecurityException.class,()->TeamDeviceUpdate.accept(next,Map.of("phase","AVAILABLE","installed",INSTALLED,
                "target",OFFER,"version","1","approved",true),OFFER,NOW,NOW));
        assertThrows(SecurityException.class,()->TeamDeviceUpdate.accept(next,Map.of("phase","AVAILABLE","installed",INSTALLED,
                "target","e".repeat(64),"version","1"),OFFER,NOW,NOW));
        var current=TeamDeviceUpdate.accept(next,Map.of("phase","UNPUBLISHED","installed",OFFER,"version","2"),
                OFFER,NOW,NOW);
        assertThat(current.view().phase()).isEqualTo("CURRENT");
        assertThat(current.view().offer()).isNull();
    }

    @Test void restartingOriginalVersionDuringShutdownReportsRetentionWithoutClaimingSuccess() {
        var start=Map.of("phase","STARTED","installed",INSTALLED,"version","1");
        var original=TeamDeviceUpdate.accept(null,start,OFFER,NOW,NOW);
        var waiting=TeamDeviceUpdate.accept(original,Map.of("phase","WAITING","installed",INSTALLED,
                "target",OFFER,"version","2"),OFFER,NOW.plusSeconds(1),NOW);
        assertThrows(SecurityException.class,()->TeamDeviceUpdate.accept(waiting,start,null,NOW.plusSeconds(2),NOW));
        var resumed=TeamDeviceUpdate.accept(waiting,start,null,NOW.plusSeconds(3),NOW.plusSeconds(2));
        assertThat(resumed.view().phase()).isEqualTo("RETAINED");
        assertThat(resumed.view().version()).isEqualTo("1");
        assertThat(resumed.view().updatedAt()).isNull();
        assertThat(resumed.pending()).isNull();
        assertThat(resumed.consent()).isNull();
    }

    @Test void clocksAndDigestsBoundConsentIndependentOfCheckFrequencyAndTransferReports() {
        var next=TeamDeviceUpdate.accept(null,Map.of("phase","AVAILABLE","installed",INSTALLED,
                "target",OFFER,"version","1"),OFFER,NOW,NOW).approve(OFFER,NOW);
        assertThat(next.consent().permits(OFFER,NOW.plusSeconds(89),false)).isTrue();
        assertThat(next.consent().permits(OFFER,NOW.plusSeconds(90),false)).isFalse();
        assertThat(next.consent().permits(INSTALLED,NOW,false)).isFalse();
        assertThat(next.consent().permits(OFFER,NOW,true)).isFalse();
        var checking=Map.of("phase","CHECKING","installed",INSTALLED,"version","1");
        assertThat(TeamDeviceUpdate.accept(next,checking,OFFER,NOW.plusSeconds(90),NOW).consent()).isNull();
        var downloaded=next.downloaded(NOW);
        assertThat(downloaded.consent().permits(OFFER,NOW,false)).isFalse();
        assertThat(downloaded.consent().permits(OFFER,NOW,true)).isTrue();
        assertThat(downloaded.consent().permits(OFFER,NOW.plusSeconds(3600),true)).isFalse();
        assertThat(downloaded.consent().permits(INSTALLED,NOW,true)).isFalse();
        var verifying=Map.of("phase","VERIFYING","installed",INSTALLED,"version","1");
        assertThat(TeamDeviceUpdate.accept(downloaded,verifying,"e".repeat(64),NOW,NOW).consent()).isNull();
        assertThat(TeamDeviceUpdate.accept(downloaded,verifying,OFFER,NOW.plusSeconds(10),NOW).consent())
                .isEqualTo(downloaded.consent());
    }
}
