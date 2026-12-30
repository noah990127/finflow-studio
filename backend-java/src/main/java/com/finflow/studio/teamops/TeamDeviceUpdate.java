package com.finflow.studio.teamops;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static com.finflow.studio.teamops.TeamDevices.invalid;

/** An advisory report for one paired desktop. It grants no access and never refreshes presence.
 * Only the view goes to the owner. The pending installer digest stays on the server. */
record TeamDeviceUpdate(View view, String pending) {
    record View(String phase, String version, String targetVersion, Integer progress,
                Instant reportedAt, Instant checkedAt, Instant updatedAt, String updatedVersion,
                Instant phaseStartedAt, Integer downloadedBytes, Integer totalBytes, Integer bytesPerSecond) {}
    record Snapshot(View update, String control, boolean online) {}

    private static final Set<String> PHASES=Set.of("STARTED","CHECKING","CURRENT","UNPUBLISHED","DOWNLOADING",
            "VERIFYING","PREPARING","WAITING","INSTALLING","DEFERRED","INCOMPATIBLE","CHECK_FAILED",
            "DOWNLOAD_FAILED","VERIFY_FAILED","INSTALL_FAILED","SETUP_REQUIRED","MANUAL");
    private static final Set<String> CHECKED=Set.of("CURRENT","UNPUBLISHED","DOWNLOADING","CHECK_FAILED",
            "DEFERRED","INCOMPATIBLE","DOWNLOAD_FAILED");
    private static final Set<String> STAGING=Set.of("PREPARING","WAITING","INSTALLING");

    static TeamDeviceUpdate accept(TeamDeviceUpdate previous,Map<?,?> body,String published,Instant now,Instant lastLogin) {
        if (!(body.get("phase") instanceof String phase) || !PHASES.contains(phase)
                || !(body.get("version") instanceof String version) || !version.matches("[a-zA-Z0-9][a-zA-Z0-9.+_-]{0,63}"))
            throw invalid();
        boolean standalone=phase.equals("MANUAL") || phase.equals("SETUP_REQUIRED");
        boolean downloading=phase.equals("DOWNLOADING");
        boolean staging=STAGING.contains(phase);
        boolean detailed=downloading && body.containsKey("downloadedBytes");
        if (!body.keySet().equals(standalone ? Set.of("phase","version") :
                detailed ? Set.of("phase","version","installed","progress","downloadedBytes","totalBytes","bytesPerSecond") :
                downloading ? Set.of("phase","version","installed","progress") :
                staging ? Set.of("phase","version","installed","target") : Set.of("phase","version","installed"))) throw invalid();
        if (!standalone && (!(body.get("installed") instanceof String digest) || !digest.matches("[a-f0-9]{64}"))) throw invalid();
        var installed=(String)body.get("installed");
        var target=body.get("target");
        if (staging && (!(target instanceof String) || !target.equals(published) || target.equals(installed))) throw invalid();
        if (phase.equals("CURRENT") && !installed.equals(published) || phase.equals("UNPUBLISHED") && published!=null)
            throw invalid();
        if (downloading && (!(body.get("progress") instanceof Integer pct) || pct<0 || pct>100)) throw invalid();

        // Only accept a bounded, self-consistent sample. No file paths, arbitrary
        // strings, release digests or error messages are returned to the browser.
        if (detailed && (!(body.get("totalBytes") instanceof Integer total) || total<=0 || total>512*1024*1024 ||
                !(body.get("downloadedBytes") instanceof Integer done) || done<0 || done>total ||
                !(body.get("bytesPerSecond") instanceof Integer speed) || speed<0 || speed>total ||
                (Integer)body.get("progress")!=Math.min(99,done*100L/total))) throw invalid();

        var old=previous==null?null:previous.view();
        Instant checked=old==null?null:old.checkedAt();
        Instant updated=old==null?null:old.updatedAt();
        String updatedVersion=old==null?null:old.updatedVersion();
        String targetVersion=null;
        if (CHECKED.contains(phase) && !(downloading && old!=null && old.phase().equals(phase))) checked=now;
        if (phase.equals("WAITING") || phase.equals("INSTALLING")) {
            // This message is from the NEW installer's commit process, not a running new worker.
            targetVersion=version;
            version=old==null?null:old.version();
        }
        // A successful claim from the restarted worker precedes STARTED. CHECKING is also
        // sent by that worker if its first status POST was lost during reconnection.
        if (old!=null && previous.pending()!=null && (phase.equals("STARTED") || phase.equals("CHECKING"))) {
            if (lastLogin==null || lastLogin.isBefore(old.reportedAt())) throw invalid();
            if (previous.pending().equals(installed) && (old.targetVersion()==null || old.targetVersion().equals(version))) {
                updated=now;
                updatedVersion=version;
                if (phase.equals("STARTED")) phase="UPDATED";
            } else if (old.phase().equals("INSTALLING") && phase.equals("STARTED")) {
                phase="RETAINED";
            }
        }
        Instant phaseStartedAt=downloading && old!=null && phase.equals(old.phase())
                && old.progress()!=null && old.progress()<=(Integer)body.get("progress")
                && old.phaseStartedAt()!=null ? old.phaseStartedAt() : now;
        return new TeamDeviceUpdate(new View(phase,version,targetVersion,(Integer)body.get("progress"),now,
                checked,updated,updatedVersion,phaseStartedAt,(Integer)body.get("downloadedBytes"),
                (Integer)body.get("totalBytes"),(Integer)body.get("bytesPerSecond")),staging?(String)target:null);
    }
}
