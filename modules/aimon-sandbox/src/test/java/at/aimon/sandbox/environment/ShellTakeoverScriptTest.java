package at.aimon.sandbox.environment;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ShellWrapper#takeover} run by bash against owner records the agent could have forged (the shell directory is
 * the agent's to write): none of them may turn into a kill of anything but a verified, dead holder.
 */
class ShellTakeoverScriptTest {

    @TempDir
    Path dir;

    private int run(String owner) throws IOException, InterruptedException {
        final Path file = dir.resolve("owner");
        Files.writeString(file, owner + "\n");
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(Duration.ofHours(1))));
        final Process bash = new ProcessBuilder("/bin/bash", "-c",
                ShellWrapper.takeover(dir.toString(), "self/1", Duration.ofSeconds(3))).redirectErrorStream(true)
                .start();
        assertThat(bash.waitFor(20, TimeUnit.SECONDS)).isTrue();
        return bash.exitValue();
    }

    @Test
    @DisplayName("pid 1 and pid 0 are never killed, whatever start time the record claims")
    void initIsNeverAHolder() throws Exception {
        assertThat(run("forged 1 anything")).isEqualTo(ShellWrapper.TAKEOVER_NO_OWNER_EXIT);
        assertThat(run("forged 0 anything")).isEqualTo(ShellWrapper.TAKEOVER_NO_OWNER_EXIT);
    }

    @Test
    @DisplayName("a record without a start time, or with '-', cannot be verified and is left alone")
    void anUnverifiableHolderIsLeftAlone() throws Exception {
        assertThat(run("other/1 99999")).isEqualTo(ShellWrapper.TAKEOVER_UNVERIFIABLE_EXIT);
        assertThat(run("other/1 99999 -")).isEqualTo(ShellWrapper.TAKEOVER_UNVERIFIABLE_EXIT);
    }

    @Test
    @DisplayName("a pid whose start time does not match is gone; this JVM's own record is never taken over")
    void goneAndSelf() throws Exception {
        assertThat(run("other/1 99999 not-its-start")).isEqualTo(ShellWrapper.TAKEOVER_GONE_EXIT);
        assertThat(run("self/1 99999 x")).isEqualTo(ShellWrapper.TAKEOVER_SELF_EXIT);
    }
}
