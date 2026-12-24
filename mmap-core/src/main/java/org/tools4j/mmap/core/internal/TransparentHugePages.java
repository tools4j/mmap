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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

/**
 * Transparent huge pages of Linux for mapped files: their size, and whether a file is on {@code tmpfs} backing only
 * advised mappings with them, as mounted with {@code huge=advise}.
 */
public enum TransparentHugePages {
    ;
    private static final Path SYSFS = Paths.get("/sys/kernel/mm/transparent_hugepage");
    private static final Path MOUNT_INFO = Paths.get("/proc/self/mountinfo");
    private static final String TMPFS = "tmpfs";
    private static final String HUGE_OPTION = "huge=";
    /** The huge option of a tmpfs mount without one */
    static final String NEVER = "never";
    static final String ADVISE = "advise";

    /**
     * Returns the size of transparent huge pages, read once per JVM.
     *
     * @return the size in bytes, for instance 2097152, or 0 if the kernel has none or the platform is not Linux
     */
    public static long size() {
        return Size.SIZE;
    }

    /**
     * Returns whether the given file is on {@code tmpfs} that backs mappings with transparent huge pages only if they
     * are advised to: mounted with {@code huge=advise}, and not overridden by {@code deny} or {@code force} in
     * {@code /sys/kernel/mm/transparent_hugepage/shmem_enabled}. Reads the mount table, so this is not for hot paths.
     *
     * @param file a file or directory, or a file not created yet in an existing directory
     * @return true if advice decides whether the file's pages are huge, false otherwise, also if not Linux
     * @throws IOException if neither the file nor its parent directory exists, or the mount table cannot be read
     */
    public static boolean adviceOnly(final File file) throws IOException {
        if (size() == 0) {
            return false;
        }
        final String shmemEnabled = selected(read(SYSFS.resolve("shmem_enabled")));
        if ("deny".equals(shmemEnabled) || "force".equals(shmemEnabled)) {
            return false;
        }
        final File absolute = file.getAbsoluteFile();
        final File existing = absolute.exists() ? absolute : absolute.getParentFile();
        final String path = existing.toPath().toRealPath().toString();
        return ADVISE.equals(hugeOption(path, Arrays.asList(read(MOUNT_INFO).split("\n"))));
    }

    /**
     * Returns the huge option of the mount containing the given path, from lines of {@code /proc/self/mountinfo}: the
     * longest mount point containing it, the last one mounted over it if there are several.
     *
     * @param path      a real path
     * @param mountInfo the lines of the mount table
     * @return the value of the huge option if the mount is tmpfs, {@link #NEVER} if it has none, and null if the
     *         mount is not tmpfs or not found
     */
    static String hugeOption(final String path, final List<String> mountInfo) {
        String option = null;
        int matched = -1;
        for (final String line : mountInfo) {
            //id parent major:minor root mount-point options [optional...] - type source super-options
            final String[] fields = line.split(" ");
            final int separator = separator(fields);
            if (separator < 0) {
                continue;
            }
            final String mountPoint = unescape(fields[4]);
            if (mountPoint.length() >= matched && contains(mountPoint, path)) {
                matched = mountPoint.length();
                option = TMPFS.equals(fields[separator + 1]) ? hugeOption(fields[separator + 3]) : null;
            }
        }
        return option;
    }

    /** Returns the index of the separator before the file system type, or -1 if the line is incomplete */
    private static int separator(final String[] fields) {
        for (int i = 6; i < fields.length - 3; i++) {
            if ("-".equals(fields[i])) {
                return i;
            }
        }
        return -1;
    }

    private static String hugeOption(final String superOptions) {
        for (final String option : superOptions.split(",")) {
            if (option.startsWith(HUGE_OPTION)) {
                return option.substring(HUGE_OPTION.length());
            }
        }
        return NEVER;
    }

    private static boolean contains(final String mountPoint, final String path) {
        return mountPoint.equals("/") || path.equals(mountPoint) || path.startsWith(mountPoint + "/");
    }

    /** Unescapes the octal escapes of the mount table, for instance {@code \040} for a space */
    static String unescape(final String field) {
        if (field.indexOf('\\') < 0) {
            return field;
        }
        final StringBuilder sb = new StringBuilder(field.length());
        for (int i = 0; i < field.length(); i++) {
            final char c = field.charAt(i);
            if (c == '\\' && i + 3 < field.length() && isOctal(field, i + 1)) {
                sb.append((char) Integer.parseInt(field.substring(i + 1, i + 4), 8));
                i += 3;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean isOctal(final String field, final int start) {
        for (int i = start; i < start + 3; i++) {
            if (field.charAt(i) < '0' || field.charAt(i) > '7') {
                return false;
            }
        }
        return true;
    }

    /** Returns the selected value of a sysfs setting, the one in brackets, e.g. never of {@code [never] deny} */
    static String selected(final String setting) {
        final int start = setting.indexOf('[');
        final int end = setting.indexOf(']', start + 1);
        return start >= 0 && end > start ? setting.substring(start + 1, end) : setting.trim();
    }

    private static String read(final Path path) throws IOException {
        //not Files.readString, which throws on malformed bytes, such as a mount point in another encoding
        //noinspection ReadWriteStringCanBeUsed
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    /** The size of transparent huge pages, read when first needed */
    private static final class Size {
        static final long SIZE = readSize();

        private static long readSize() {
            if (!OS.LINUX) {
                return 0;
            }
            try {
                return Long.parseLong(read(SYSFS.resolve("hpage_pmd_size")).trim());
            } catch (final IOException | NumberFormatException e) {
                return 0;//no transparent huge pages
            }
        }
    }
}
