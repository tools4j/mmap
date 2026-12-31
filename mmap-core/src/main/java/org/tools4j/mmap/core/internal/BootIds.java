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
package org.tools4j.mmap.core.internal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.tools4j.mmap.core.platform.OS;

/**
 * The boot ID of the host, an ID of the running operating system that changes with every boot and differs between
 * hosts, so that files shared between hosts, for instance on a network file system, can tell which host and boot
 * wrote them. Containers sharing a kernel share its boot ID.
 * <ul>
 *     <li>Linux: {@code /proc/sys/kernel/random/boot_id}</li>
 *     <li>macOS: {@code kern.bootsessionuuid}, through {@code sysctl}</li>
 *     <li>Windows: a name-based UUID of the machine GUID ({@code MachineGuid} under
 *     {@code HKLM\SOFTWARE\Microsoft\Cryptography}) and the boot count ({@code BootId} under
 *     {@code HKLM\SYSTEM\CurrentControlSet\Control\Session Manager\Memory Management\PrefetchParameters}), through
 *     {@code reg query}; cloned machines with the same GUID have the same ID at the same boot count</li>
 * </ul>
 * The ID is read once per JVM, on first use, and unknown if reading it fails or the platform is another one.
 */
public enum BootIds {
    ;
    private static final UUID UNKNOWN = new UUID(0, 0);
    private static final long PROCESS_TIMEOUT_SECONDS = 10;
    private static final String WINDOWS_MACHINE_KEY = "HKLM\\SOFTWARE\\Microsoft\\Cryptography";
    private static final String WINDOWS_BOOT_KEY =
            "HKLM\\SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Memory Management\\PrefetchParameters";
    private static final AtomicReference<UUID> CURRENT = new AtomicReference<>();

    /**
     * Returns the boot ID of the host. Reads it on first use, racing threads each reading it, the first to publish it
     * wins; allocates and, on macOS and Windows, runs a process, once per JVM.
     *
     * @return the boot ID, null if unknown
     */
    public static UUID current() {
        UUID id = CURRENT.get();
        if (id == null) {
            final UUID read = read();
            id = CURRENT.compareAndSet(null, read) ? read : CURRENT.get();
        }
        return id == UNKNOWN ? null : id;
    }

    private static UUID read() {
        try {
            if (OS.LINUX) {
                return UUID.fromString(Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).trim());
            }
            if (OS.MAC) {
                return UUID.fromString(run("sysctl", "-n", "kern.bootsessionuuid").trim());
            }
            if (OS.WINDOWS) {
                final String machineGuid = registryValue(WINDOWS_MACHINE_KEY, "MachineGuid");
                final String bootCount = registryValue(WINDOWS_BOOT_KEY, "BootId");
                return UUID.nameUUIDFromBytes((machineGuid + "/" + bootCount).getBytes(StandardCharsets.UTF_8));
            }
        } catch (final IOException | RuntimeException e) {
            return UNKNOWN;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return UNKNOWN;
        }
        return UNKNOWN;
    }

    /** Returns the value of the given registry entry, the last word of the line naming it in the output */
    private static String registryValue(final String key, final String name) throws IOException, InterruptedException {
        for (final String line : run("reg", "query", key, "/v", name).split("\\R")) {
            final List<String> words = List.of(line.trim().split("\\s+"));
            if (words.size() >= 3 && words.get(0).equals(name)) {
                return words.get(words.size() - 1);
            }
        }
        throw new IOException("No registry value " + name + " in " + key);
    }

    /** Runs the given command, returning its output, the output being small enough not to block the process */
    private static String run(final String... command) throws IOException, InterruptedException {
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Command failed: " + String.join(" ", command));
            }
            return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            process.destroyForcibly();
        }
    }
}
