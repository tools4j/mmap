/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2016-2026 tools4j.org (Marco Terzer, Anton Anufriev)
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package org.tools4j.mmap.perf;

import net.openhft.chronicle.queue.ChronicleQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tools4j.mmap.core.idle.IdleMode;
import org.tools4j.mmap.mapping.config.TouchAheadMode;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfigurations;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Smoke test for {@link QueuePerf} with {@link PerfOptions} parsed from command line arguments.
 */
public class QueuePerfTest {

    @TempDir
    File tempDir;

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "--queue mmap --senders 2 --receivers 2",
            "--queue mmap --strategy SyncMappingStrategy --region-size 64k --reader iterator",
            "--queue mmap --strategy AsyncMappingStrategy --rate 0 --reader iterator",
            "--queue mmap --senders 3 --receivers 2 --reader iterator",
            "--queue mmap --map-ahead 5 --mapping-idler busy_spin --region-size 64k",
            "--queue mmap --touch-ahead region --region-size 64k",
            "--queue mmap --prefill both --region-size 64k",
            "--queue mmap --prefill payload --strategy SyncMappingStrategy",
            "--queue mmap --checksums on --senders 2",
            "--queue mmap --sync on --sync-interval 1ms --senders 2",
            "--queue mmap --sync on --sync-request 1 --durable-only --syncer-idler busy_spin --senders 2",
            "--queue mmap --sync on --sync-request 100 --durable-only --reader iterator",
            "--queue mmap --senders 2 --pin 0-3",
            "--queue mmap --pin --receivers 1",
            "--queue chronicle --senders 2 --receivers 2"
    })
    public void runCompletesAndDeletesQueueFiles(final String args) throws Throwable {
        //given
        final PerfOptions options = PerfOptions.parse((args + " --messages 20k --warmup 1k --rate 200k --length 64" +
                " --timeout 60 --dir " + tempDir).split(" "));

        //when
        QueuePerf.run(Objects.requireNonNull(options));

        //then
        assertThat(tempDir.list()).isEmpty();
    }

    @Test
    public void durableOnlyRunWithoutSyncsIsRejected() {
        //given: no sync requests, and the default sync interval being zero
        final PerfOptions options = Objects.requireNonNull(PerfOptions.parse("--queue", "mmap", "--sync", "on",
                "--durable-only", "--dir", tempDir.toString()));
        final String syncInterval = System.getProperty(QueueConfigurations.SYNC_INTERVAL_PROPERTY);
        System.setProperty(QueueConfigurations.SYNC_INTERVAL_PROPERTY, "0");
        try {
            //when + then
            assertThatThrownBy(() -> QueuePerf.run(options))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("need sync requests or a sync interval");
        } finally {
            if (syncInterval == null) {
                System.clearProperty(QueueConfigurations.SYNC_INTERVAL_PROPERTY);
            } else {
                System.setProperty(QueueConfigurations.SYNC_INTERVAL_PROPERTY, syncInterval);
            }
        }
        assertThat(tempDir.list()).isEmpty();
    }

    @Test
    public void chronicleQueueVersionMatchesChronicleOnClassPath() throws IOException {
        //given
        final Properties pom = new Properties();
        try (final InputStream in = ChronicleQueue.class.getResourceAsStream(
                "/META-INF/maven/net.openhft/chronicle-queue/pom.properties")) {
            pom.load(Objects.requireNonNull(in));
        }

        //when
        final String version = QueuePerf.chronicleQueueVersion();

        //then
        assertThat(version).isEqualTo(pom.getProperty("version"));
    }

    @Test
    public void parseAppliesDefaultsAndValues() {
        assertThat(PerfOptions.parse("--help")).isNull();
        final PerfOptions defaults = Objects.requireNonNull(PerfOptions.parse());
        assertThat(defaults.queue()).isEqualTo(PerfOptions.QueueType.MMAP);
        assertThat(defaults.messages()).isEqualTo(11_000_000);
        assertThat(defaults.warmup()).isEqualTo(1_000_000);
        assertThat(defaults.rate()).isEqualTo(1_000_000);
        assertThat(defaults.receivers()).isEqualTo(2);
        assertThat(defaults.reader()).isEqualTo(PerfOptions.ReaderType.POLLER);
        assertThat(Objects.requireNonNull(PerfOptions.parse("--reader", "Iterator")).reader())
                .isEqualTo(PerfOptions.ReaderType.ITERATOR);
        assertThat(defaults.prefill()).isNull();
        final PerfOptions.PrefillMode header =
                Objects.requireNonNull(PerfOptions.parse("--prefill", "Header")).prefill();
        assertThat(header).isEqualTo(PerfOptions.PrefillMode.HEADER);
        assertThat(header.header()).isTrue();
        assertThat(header.payload()).isFalse();
        assertThat(defaults.checksums()).isNull();
        assertThat(Objects.requireNonNull(PerfOptions.parse("--checksums", "On")).checksums())
                .isEqualTo(ChecksumMode.ON);
        assertThat(defaults.sync()).isNull();
        assertThat(defaults.syncInterval()).isEqualTo(PerfOptions.DEFAULT_SYNC_INTERVAL);
        final PerfOptions sync = Objects.requireNonNull(PerfOptions.parse("--sync", "On", "--sync-interval", "10ms"));
        assertThat(sync.sync()).isEqualTo(SyncMode.ON);
        assertThat(sync.syncInterval()).isEqualTo(10_000_000);
        assertThat(Objects.requireNonNull(PerfOptions.parse("--sync-interval", "0")).syncInterval()).isZero();
        assertThat(defaults.syncRequest()).isZero();
        assertThat(defaults.durableOnly()).isFalse();
        assertThat(defaults.syncerIdler()).isNull();
        assertThat(defaults.touchAhead()).isNull();
        assertThat(Objects.requireNonNull(PerfOptions.parse("--touch-ahead", "adaptive")).touchAhead())
                .isEqualTo(TouchAheadMode.ADAPTIVE);
        assertThat(defaults.mappingIdler()).isNull();
        assertThat(Objects.requireNonNull(PerfOptions.parse("--mapping-idler", "busy_spin")).mappingIdler())
                .isEqualTo(IdleMode.BUSY_SPIN);
        final PerfOptions durable = Objects.requireNonNull(PerfOptions.parse("--sync-request", "1k",
                "--durable-only", "--syncer-idler", "Busy_Spin"));
        assertThat(durable.syncRequest()).isEqualTo(1000);
        assertThat(durable.durableOnly()).isTrue();
        assertThat(durable.syncerIdler()).isEqualTo(IdleMode.BUSY_SPIN);

        final PerfOptions options = Objects.requireNonNull(PerfOptions.parse("--queue", "Chronicle",
                "--messages", "2_500k", "--warmup", "1_000", "--rate", "0", "--senders", "3", "--keep"));
        assertThat(options.queue()).isEqualTo(PerfOptions.QueueType.CHRONICLE);
        assertThat(options.messages()).isEqualTo(2_500_000);
        assertThat(options.warmup()).isEqualTo(1_000);
        assertThat(options.rate()).isZero();
        assertThat(options.senders()).isEqualTo(3);
        assertThat(options.keep()).isTrue();
        assertThat(defaults.pinCpus()).isNull();

        final PerfOptions pinned = Objects.requireNonNull(PerfOptions.parse("--pin", "6,2,4", "--keep"));
        assertThat(pinned.pinCpus()).containsExactly(6, 2, 4);
        assertThat(pinned.keep()).isTrue();
        final PerfOptions pinDefault = Objects.requireNonNull(PerfOptions.parse("--pin", "--keep"));
        assertThat(pinDefault.pinCpus()).startsWith(2);
        assertThat(pinDefault.keep()).isTrue();
    }

    @Test
    public void parseRejectsInvalidArguments() {
        assertThatThrownBy(() -> PerfOptions.parse("--unknown", "1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown option");
        assertThatThrownBy(() -> PerfOptions.parse("--messages"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Missing value");
        assertThatThrownBy(() -> PerfOptions.parse("--messages", "1x"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid number");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "kafka"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be one of");
        assertThatThrownBy(() -> PerfOptions.parse("--warmup", "2m", "--messages", "1m"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--warmup");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "chronicle", "--reader", "iterator"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only supported");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "chronicle", "--prefill", "both"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only supported");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "chronicle", "--checksums", "on"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only supported");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "chronicle", "--sync", "on"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only supported");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "chronicle", "--sync-interval", "1ms"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only supported");
        assertThatThrownBy(() -> PerfOptions.parse("--sync", "off", "--sync-interval", "1ms"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("other than off");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "chronicle", "--sync-request", "1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only supported");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "chronicle", "--durable-only"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only supported");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "chronicle", "--syncer-idler", "busy_spin"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only supported");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "chronicle", "--touch-ahead", "off"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only supported");
        assertThatThrownBy(() -> PerfOptions.parse("--queue", "chronicle", "--mapping-idler", "busy_spin"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only supported");
        assertThatThrownBy(() -> PerfOptions.parse("--sync", "off", "--sync-request", "1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("other than off");
        assertThatThrownBy(() -> PerfOptions.parse("--sync", "off", "--durable-only"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("other than off");
        assertThatThrownBy(() -> PerfOptions.parse("--durable-only", "--sync-interval", "0"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--durable-only requires");
        assertThatThrownBy(() -> PerfOptions.parse("--sync-request", "-1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must not be negative");
        assertThatThrownBy(() -> PerfOptions.parse("--syncer-idler", "sleepy"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be one of");
        assertThatThrownBy(() -> PerfOptions.parse("--sync-interval", "10"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid duration");
        assertThatThrownBy(() -> PerfOptions.parse("--sync-interval", "-1ms"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must not be negative");
        assertThatThrownBy(() -> PerfOptions.parse("--checksums", "sometimes"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be one of");
        assertThatThrownBy(() -> PerfOptions.parse("--prefill", "all"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be one of");
        assertThatThrownBy(() -> PerfOptions.parse("--strategy", "SyncMappingStrategy", "--map-ahead", "4"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("async mapping");
        assertThatThrownBy(() -> PerfOptions.parse("--pin", "1,x"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid CPU list");
        assertThatThrownBy(() -> PerfOptions.parse("--pin", "1,1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid CPU list");
    }
}
