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
package org.tools4j.mmap.mapping.config;

import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.core.idle.IdleMode;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.core.internal.SystemProperties.PropertyInstance;
import org.tools4j.mmap.core.logging.LoggingLifecycleListener;
import org.tools4j.mmap.core.pinning.CpuLists;
import org.tools4j.mmap.core.pinning.CpuPinning;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.AsyncRuntimeInstances;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.impl.AsyncRuntimeImpl;
import org.tools4j.mmap.mapping.impl.MappingResources;
import org.tools4j.mmap.mapping.impl.MappingValidations;
import org.tools4j.mmap.mapping.impl.StandardFileInitialiser;

import java.util.Locale;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.tools4j.mmap.core.internal.SystemProperties.booleanProperty;
import static org.tools4j.mmap.core.internal.SystemProperties.durationNanosProperty;
import static org.tools4j.mmap.core.internal.SystemProperties.enumProperty;
import static org.tools4j.mmap.core.internal.SystemProperties.instanceProperty;
import static org.tools4j.mmap.core.internal.SystemProperties.intProperty;
import static org.tools4j.mmap.core.internal.SystemProperties.longProperty;
import static org.tools4j.mmap.core.internal.SystemProperties.namedOrClassInstanceProperty;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Defines default configuration values for mappings and system property names to override them. The
 * {@code default..()} methods return the value of the respective system property if set, and the default value
 * otherwise. Property values are validated when read, and an {@link IllegalArgumentException} is thrown for an invalid
 * value.
 * <p>
 * The values returned by these methods are used by the system default configurations such as
 * {@link MappingConfig#getDefault()}, {@link MappingStrategyConfig#getDefault()},
 * {@link AsyncMappingConfig#getDefault()} and {@link AsyncUnmappingConfig#getDefault()}, and by configurators for
 * values that are not explicitly set.
 */
public enum MappingConfigurations {
    ;
    /**
     * Name of the system property to override the default minimum file size (and file size increment) in expand-file
     * mode.
     */
    public static final String MIN_FILE_SIZE_PROPERTY = "mmap.mapping.minFileSize";
    /**
     * The default minimum file size (and file size increment) in expand-file mode, used if system property
     * {@value #MIN_FILE_SIZE_PROPERTY} is not set.
     */
    public static final long MIN_FILE_SIZE_DEFAULT = 0;
    /** Name of the system property to override the default maximum file size. */
    public static final String MAX_FILE_SIZE_PROPERTY = "mmap.mapping.maxFileSize";
    /** The default maximum file size, used if system property {@value #MAX_FILE_SIZE_PROPERTY} is not set. */
    public static final long MAX_FILE_SIZE_DEFAULT = 2L*1024*1024*1024;
    /** Name of the system property to override the default expand-file flag. */
    public static final String EXPAND_FILE_PROPERTY = "mmap.mapping.expandFile";
    /** The default expand-file flag, used if system property {@value #EXPAND_FILE_PROPERTY} is not set. */
    public static final boolean EXPAND_FILE_DEFAULT = false;
    /** Name of the system property to override the default roll-files flag. */
    public static final String ROLL_FILES_PROPERTY = "mmap.mapping.rollFiles";
    /** The default roll-files flag, used if system property {@value #ROLL_FILES_PROPERTY} is not set. */
    public static final boolean ROLL_FILES_DEFAULT = true;
    /** Name of the system property to override the default maximum number of files kept open in roll-files mode. */
    public static final String MAX_OPEN_FILES_PROPERTY = "mmap.mapping.maxOpenFiles";
    /**
     * The default maximum number of files kept open in roll-files mode, used if system property
     * {@value #MAX_OPEN_FILES_PROPERTY} is not set.
     */
    public static final int MAX_OPEN_FILES_DEFAULT = 4;
    /** Name of the system property to override the default number of files to create ahead in roll-files mode. */
    public static final String FILES_TO_CREATE_AHEAD_PROPERTY = "mmap.mapping.filesToCreateAhead";
    /**
     * The default number of files to create ahead in roll-files mode, used if system property
     * {@value #FILES_TO_CREATE_AHEAD_PROPERTY} is not set.
     */
    public static final int FILES_TO_CREATE_AHEAD_DEFAULT = 0;
    /** Name of the system property to override the default region size. */
    public static final String REGION_SIZE_PROPERTY = "mmap.mapping.regionSize";
    /**
     * The default region size, used if system property {@value #REGION_SIZE_PROPERTY} is not set: 2 MB, the smallest
     * region size that can be backed by huge pages (on x86-64 and aarch64 with 4k pages, for instance for files on a
     * tmpfs with transparent huge pages enabled), and large enough to keep unmapping, with its TLB shootdowns
     * interrupting other threads of the process, rare when data is accessed sequentially.
     */
    public static final int REGION_SIZE_DEFAULT = (int)Math.max(2*1024*1024, REGION_SIZE_GRANULARITY);
    /**
     * Name of the system property to override the overlap size chosen for a mapping configured with
     * {@link MappingConfig#OVERLAP_SIZE_AUTO} anywhere but on {@code hugetlbfs}, where it is 0.
     */
    public static final String OVERLAP_SIZE_PROPERTY = "mmap.mapping.overlapSize";
    /**
     * The overlap size chosen for a mapping configured with {@link MappingConfig#OVERLAP_SIZE_AUTO} anywhere but on
     * {@code hugetlbfs}, used if system property {@value #OVERLAP_SIZE_PROPERTY} is not set: 64 KB, a multiple of all
     * common OS page sizes (4 KB, 16 KB and 64 KB). A configuration with a smaller region size must set a smaller
     * overlap size.
     */
    public static final int OVERLAP_SIZE_DEFAULT = (int)Math.max(64*1024, REGION_SIZE_GRANULARITY);
    /** Name of the system property to override the default initial mapping pool size. */
    public static final String INITIAL_MAPPING_POOL_SIZE_PROPERTY = "mmap.mapping.initialMappingPoolSize";
    /**
     * The default initial mapping pool size, used if system property {@value #INITIAL_MAPPING_POOL_SIZE_PROPERTY} is
     * not set.
     */
    public static final int INITIAL_MAPPING_POOL_SIZE_DEFAULT = 64;

    /** Name of the system property to override the default ring cache size for mapped regions. */
    public static final String REGION_CACHE_SIZE_PROPERTY = "mmap.mapping.regionCacheSize";
    /**
     * The default ring cache size for mapped regions, used if system property {@value #REGION_CACHE_SIZE_PROPERTY} is
     * not set.
     */
    public static final int REGION_CACHE_SIZE_DEFAULT = 8;
    /** Name of the system property to override the default LRU cache size for mapped regions. */
    public static final String REGION_LRU_CACHE_SIZE_PROPERTY = "mmap.mapping.regionLruCacheSize";
    /**
     * The default LRU cache size for mapped regions, used if system property {@value #REGION_LRU_CACHE_SIZE_PROPERTY}
     * is not set.
     */
    public static final int REGION_LRU_CACHE_SIZE_DEFAULT = 0;
    /**
     * Name of the system property to override the default defer-unmapping flag.
     *
     * @see MappingStrategyConfig#deferUnmapping()
     */
    public static final String DEFER_UNMAPPING_PROPERTY = "mmap.mapping.deferUnmapping";
    /** The default defer-unmapping flag, used if system property {@value #DEFER_UNMAPPING_PROPERTY} is not set. */
    public static final boolean DEFER_UNMAPPING_DEFAULT = false;

    /** Name of the system property to override the default async-mapping flag. */
    public static final String ASYNC_MAPPING_PROPERTY = "mmap.mapping.asyncMapping";
    /** The default async-mapping flag, used if system property {@value #ASYNC_MAPPING_PROPERTY} is not set. */
    public static final boolean ASYNC_MAPPING_DEFAULT = true;
    /** Name of the system property to override the default async-unmapping flag. */
    public static final String ASYNC_UNMAPPING_PROPERTY = "mmap.mapping.asyncUnmapping";
    /** The default async-unmapping flag, used if system property {@value #ASYNC_UNMAPPING_PROPERTY} is not set. */
    public static final boolean ASYNC_UNMAPPING_DEFAULT = true;

    /** Name of the system property to override the default number of regions to map ahead. */
    public static final String REGIONS_TO_MAP_AHEAD_PROPERTY = "mmap.mapping.async.regionsToMapAhead";
    /**
     * The default number of regions to map ahead, used if system property {@value #REGIONS_TO_MAP_AHEAD_PROPERTY} is
     * not set.
     */
    public static final int REGIONS_TO_MAP_AHEAD_DEFAULT = 4;
    /** Name of the system property to override the default ahead-mapping cache size. */
    public static final String AHEAD_MAPPING_CACHE_SIZE_PROPERTY = "mmap.mapping.async.aheadMappingCacheSize";
    /**
     * The default ahead-mapping cache size, used if system property {@value #AHEAD_MAPPING_CACHE_SIZE_PROPERTY} is not
     * set.
     */
    public static final int AHEAD_MAPPING_CACHE_SIZE_DEFAULT = 0;
    /**
     * Name of the system property to override the default close timeout of ahead-mapping tasks, as a duration with
     * unit {@code ns}, {@code us}, {@code ms} or {@code s}, for instance {@code 5s}.
     */
    public static final String MAPPING_CLOSE_TIMEOUT_PROPERTY = "mmap.mapping.async.mappingCloseTimeout";
    /**
     * The default close timeout of ahead-mapping tasks in nanoseconds, 5 seconds, used if system property
     * {@value #MAPPING_CLOSE_TIMEOUT_PROPERTY} is not set.
     */
    public static final long MAPPING_CLOSE_TIMEOUT_DEFAULT = 5_000_000_000L;
    /** Name of the system property to override the default unmapping cache size. */
    public static final String UNMAPPING_CACHE_SIZE_PROPERTY = "mmap.mapping.async.unmappingCacheSize";
    /** The default unmapping cache size, used if system property {@value #UNMAPPING_CACHE_SIZE_PROPERTY} is not set. */
    public static final int UNMAPPING_CACHE_SIZE_DEFAULT = 32;
    /**
     * Name of the system property to override the default close timeout of unmapping tasks, as a duration with unit
     * {@code ns}, {@code us}, {@code ms} or {@code s}, for instance {@code 5s}.
     */
    public static final String UNMAPPING_CLOSE_TIMEOUT_PROPERTY = "mmap.mapping.async.unmappingCloseTimeout";
    /**
     * The default close timeout of unmapping tasks in nanoseconds, 5 seconds, used if system property
     * {@value #UNMAPPING_CLOSE_TIMEOUT_PROPERTY} is not set.
     */
    public static final long UNMAPPING_CLOSE_TIMEOUT_DEFAULT = 5_000_000_000L;
    /**
     * Name of the system property to override the idler of mapping runtimes created by default, with the name of an
     * {@link IdleMode} such as {@code BUSY_SPIN} or {@code BACKOFF}, or the class name of an {@link Idler} (with a
     * public no-arg constructor, instantiated once per property value).
     */
    public static final String MAPPING_RUNTIME_IDLER_PROPERTY = "mmap.mapping.async.mappingRuntimeIdler";
    /** The default idle mode of mapping runtimes, used if the idler property is not set. */
    public static final IdleMode MAPPING_RUNTIME_IDLER_DEFAULT = IdleMode.BACKOFF;
    /**
     * Name of the system property to pin the threads of mapping runtimes created by default to CPUs, with a CPU list
     * in Linux cpulist format such as {@code 4-7}, {@code 0,2,4,6}, {@code 4-} for CPU 4 up to the highest online
     * CPU, or {@code 4} for CPU 4 only; every mapping runtime thread is pinned to a different CPU of the list, the
     * first one free in list order, see {@link CpuPinning#threadFactory(String, boolean, int[])}. Unmapping
     * runtime threads are never pinned.
     */
    public static final String MAPPING_RUNTIME_CPUS_PROPERTY = "mmap.mapping.async.mappingRuntimeCpus";
    /** Value of the mapping runtime CPUs property for unpinned mapping runtime threads */
    public static final String MAPPING_RUNTIME_CPUS_NONE = "NONE";
    /** The default CPUs of mapping runtime threads, used if the CPUs property is not set: unpinned. */
    public static final String MAPPING_RUNTIME_CPUS_DEFAULT = MAPPING_RUNTIME_CPUS_NONE;
    /** Name of the system property to override the {@link SharingPolicy} of the default mapping runtime. */
    public static final String MAPPING_RUNTIME_SHARING_POLICY_PROPERTY = "mmap.mapping.async.mappingRuntimeSharingPolicy";
    /** The default sharing policy of the mapping runtime, used if the sharing policy property is not set. */
    public static final SharingPolicy MAPPING_RUNTIME_SHARING_POLICY_DEFAULT = SharingPolicy.SHARED;
    /**
     * Name of the system property to override the idler of unmapping runtimes created by default, with the name of an
     * {@link IdleMode} such as {@code BUSY_SPIN} or {@code BACKOFF}, or the class name of an {@link Idler} (with a
     * public no-arg constructor, instantiated once per property value).
     */
    public static final String UNMAPPING_RUNTIME_IDLER_PROPERTY = "mmap.mapping.async.unmappingRuntimeIdler";
    /** The default idle mode of unmapping runtimes, used if the idler property is not set. */
    public static final IdleMode UNMAPPING_RUNTIME_IDLER_DEFAULT = IdleMode.BACKOFF;
    /** Name of the system property to override the {@link SharingPolicy} of the default unmapping runtime. */
    public static final String UNMAPPING_RUNTIME_SHARING_POLICY_PROPERTY = "mmap.mapping.async.unmappingRuntimeSharingPolicy";
    /** The default sharing policy of the unmapping runtime, used if the sharing policy property is not set. */
    public static final SharingPolicy UNMAPPING_RUNTIME_SHARING_POLICY_DEFAULT = SharingPolicy.SHARED;

    /** Lifecycle listener property value for a listener ignoring all events. */
    public static final String NO_OP_LISTENER = "NO_OP";
    /**
     * Lifecycle listener property value for a listener logging lifecycle events at debug level to SLF4J if present on
     * the class path, and to {@link java.util.logging java.util.logging} otherwise, see
     * {@link LoggingLifecycleListener}.
     */
    public static final String LOG_DEBUG_LISTENER = "LOG_DEBUG";
    /**
     * As {@link #LOG_DEBUG_LISTENER}, but logging at info level, except for {@linkplain MappingResources#INTERNAL
     * internal resources}, which are logged at debug level.
     */
    public static final String LOG_INFO_LISTENER = "LOG_INFO";
    /**
     * As {@link #LOG_DEBUG_LISTENER}, but logging at warn level, except for {@linkplain MappingResources#INTERNAL
     * internal resources}, which are logged at debug level.
     */
    public static final String LOG_WARN_LISTENER = "LOG_WARN";
    /**
     * Name of the system property to override the default lifecycle listener, with {@value #LOG_DEBUG_LISTENER},
     * {@value #LOG_INFO_LISTENER}, {@value #LOG_WARN_LISTENER}, {@value #NO_OP_LISTENER} or the class name of a
     * {@link LifecycleListener} with a public no-arg constructor.
     */
    public static final String LIFECYCLE_LISTENER_PROPERTY = "mmap.mapping.lifecycleListener";
    /** The default lifecycle listener, used if the lifecycle listener property is not set. */
    public static final String LIFECYCLE_LISTENER_DEFAULT = LOG_DEBUG_LISTENER;

    /**
     * Name of the system property to override the default file initialiser, with the name of a standard initialiser,
     * that is, {@code LAZY}, {@code ZERO} or {@code MINUS_ONE} (see {@link FileInitialiser}), or the class name of a
     * {@link FileInitialiser} with a public no-arg constructor.
     */
    public static final String FILE_INITIALISER_PROPERTY = "mmap.mapping.fileInitialiser";
    /** The default file initialiser {@link FileInitialiser#LAZY}, used if the file initialiser property is not set. */
    public static final String FILE_INITIALISER_DEFAULT = StandardFileInitialiser.LAZY.name();
    /**
     * Name of the system property selecting how the file initialiser {@link FileInitialiser#ZERO} fills new file
     * space, with the name of a {@link ZeroFillMode}: {@code AUTO}, {@code FALLOCATE} or {@code WRITE}.
     */
    public static final String ZERO_FILL_PROPERTY = "mmap.mapping.zeroFill";
    /** The default zero fill mode, used if the zero fill property is not set. */
    public static final ZeroFillMode ZERO_FILL_DEFAULT = ZeroFillMode.AUTO;
    /**
     * Name of the system property selecting how mapping ahead pre-touches the pages of a region, with the name of a
     * {@link PreTouchMode}: {@code AUTO}, {@code MADVISE} or {@code TOUCH}.
     */
    public static final String PRE_TOUCH_PROPERTY = "mmap.mapping.preTouch";
    /** The default pre-touch mode, used if the pre-touch property is not set. */
    public static final PreTouchMode PRE_TOUCH_DEFAULT = PreTouchMode.AUTO;
    /**
     * Name of the system property choosing how mapping ahead touches pages, prototype: {@value #TOUCH_AHEAD_WHOLE}
     * pre-touches whole regions mapped ahead, {@value #TOUCH_AHEAD_NONE} touches nothing, {@value #TOUCH_AHEAD_AUTO}
     * touches ahead of a mapping's position through {@code madvise} at a distance adapting to its progress, and a
     * number touches that many bytes ahead.
     */
    public static final String TOUCH_AHEAD_PROPERTY = "mmap.mapping.touchAhead";
    /** Value of the touch-ahead property pre-touching whole regions mapped ahead */
    public static final String TOUCH_AHEAD_WHOLE = "WHOLE";
    /** Value of the touch-ahead property touching nothing */
    public static final String TOUCH_AHEAD_NONE = "NONE";
    /** Value of the touch-ahead property touching ahead at a distance adapting to the progress per round */
    public static final String TOUCH_AHEAD_AUTO = "AUTO";
    /** Value of the touch-ahead property touching ahead the peak rate, decaying, times the lead time */
    public static final String TOUCH_AHEAD_RATE_PEAK = "RATE_PEAK";
    /** Value of the touch-ahead property touching ahead the average rate plus 4 deviations times the lead time */
    public static final String TOUCH_AHEAD_RATE_EMA = "RATE_EMA";
    /** The default of the touch-ahead property. */
    public static final String TOUCH_AHEAD_DEFAULT = TOUCH_AHEAD_WHOLE;
    /** Name of the system property with the min distance in bytes of adaptive touch-ahead, prototype. */
    public static final String TOUCH_AHEAD_MIN_PROPERTY = "mmap.mapping.touchAheadMin";
    /** The default min distance of adaptive touch-ahead. */
    public static final int TOUCH_AHEAD_MIN_DEFAULT = 16 * 1024;
    /** Name of the system property with the max distance in bytes of adaptive touch-ahead, 0 for the mapping size. */
    public static final String TOUCH_AHEAD_MAX_PROPERTY = "mmap.mapping.touchAheadMax";
    /** The default max distance of adaptive touch-ahead, the mapping size. */
    public static final int TOUCH_AHEAD_MAX_DEFAULT = 0;
    /** Name of the system property with the factor of adaptive touch-ahead applied to the peak progress. */
    public static final String TOUCH_AHEAD_FACTOR_PROPERTY = "mmap.mapping.touchAheadFactor";
    /** The default factor of adaptive touch-ahead. */
    public static final int TOUCH_AHEAD_FACTOR_DEFAULT = 4;
    /** Name of the system property with the decay of the peak progress per round, as a shift: 6 for 1/64. */
    public static final String TOUCH_AHEAD_DECAY_SHIFT_PROPERTY = "mmap.mapping.touchAheadDecayShift";
    /** The default decay shift of adaptive touch-ahead. */
    public static final int TOUCH_AHEAD_DECAY_SHIFT_DEFAULT = 6;
    /** Name of the system property with the most bytes touched ahead per round, 0 for no limit; prototype. */
    public static final String TOUCH_AHEAD_CHUNK_PROPERTY = "mmap.mapping.touchAheadChunk";
    /** The default most bytes touched ahead per round, no limit. */
    public static final int TOUCH_AHEAD_CHUNK_DEFAULT = 0;
    /** Name of the system property with the lead time in microseconds of rate-based touch-ahead; prototype. */
    public static final String TOUCH_AHEAD_LEAD_MICROS_PROPERTY = "mmap.mapping.touchAheadLeadMicros";
    /** The default lead time of rate-based touch-ahead. */
    public static final int TOUCH_AHEAD_LEAD_MICROS_DEFAULT = 250;
    /**
     * Name of the system property with the half-life in microseconds of the peak rate, and of the average rate, its
     * deviation's being half of it; prototype.
     */
    public static final String TOUCH_AHEAD_HALF_LIFE_MICROS_PROPERTY = "mmap.mapping.touchAheadHalfLifeMicros";
    /** The default half-life of the peak and average rate. */
    public static final int TOUCH_AHEAD_HALF_LIFE_MICROS_DEFAULT = 1000;

    private static final AtomicReference<PropertyInstance> LIFECYCLE_LISTENER_INSTANCE = new AtomicReference<>();
    private static final LifecycleListener LOG_INFO = LifecycleListener.conditional(MappingResources.INTERNAL,
            LoggingLifecycleListener.DEBUG, LoggingLifecycleListener.INFO);
    private static final LifecycleListener LOG_WARN = LifecycleListener.conditional(MappingResources.INTERNAL,
            LoggingLifecycleListener.DEBUG, LoggingLifecycleListener.WARN);
    private static final AtomicReference<PropertyInstance> FILE_INITIALISER_INSTANCE = new AtomicReference<>();
    private static final AtomicReference<PropertyInstance> MAPPING_RUNTIME_THREAD_FACTORY_INSTANCE =
            new AtomicReference<>();
    private static final AtomicReference<PropertyInstance> MAPPING_RUNTIME_IDLER_INSTANCE = new AtomicReference<>();
    private static final AtomicReference<PropertyInstance> UNMAPPING_RUNTIME_IDLER_INSTANCE = new AtomicReference<>();
    private static final String MAPPING_RUNTIME_THREAD_NAME_PREFIX = "mapper";

    /**
     * Returns the default minimum file size (and file size increment) in expand-file mode.
     *
     * @return the value of system property {@value #MIN_FILE_SIZE_PROPERTY} if set, and {@value #MIN_FILE_SIZE_DEFAULT}
     *         otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingConfig#minFileSize()
     */
    public static long defaultMinFileSize() {
        return longProperty(MIN_FILE_SIZE_PROPERTY, MappingValidations::validateMinFileSize, MIN_FILE_SIZE_DEFAULT);
    }

    /**
     * Returns the default maximum file size.
     *
     * @return the value of system property {@value #MAX_FILE_SIZE_PROPERTY} if set, and {@value #MAX_FILE_SIZE_DEFAULT}
     *         otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingConfig#maxFileSize()
     */
    public static long defaultMaxFileSize() {
        return longProperty(MAX_FILE_SIZE_PROPERTY, MappingValidations::validateMaxFileSize, MAX_FILE_SIZE_DEFAULT);
    }

    /**
     * Returns the default expand-file flag.
     *
     * @return the value of system property {@value #EXPAND_FILE_PROPERTY} if set, and {@value #EXPAND_FILE_DEFAULT}
     *         otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingConfig#expandFile()
     */
    public static boolean defaultExpandFile() {
        return booleanProperty(EXPAND_FILE_PROPERTY, EXPAND_FILE_DEFAULT);
    }

    /**
     * Returns the default roll-files flag.
     *
     * @return the value of system property {@value #ROLL_FILES_PROPERTY} if set, and {@value #ROLL_FILES_DEFAULT}
     *         otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingConfig#rollFiles()
     */
    public static boolean defaultRollFiles() {
        return booleanProperty(ROLL_FILES_PROPERTY, ROLL_FILES_DEFAULT);
    }

    /**
     * Returns the default maximum number of files kept open in roll-files mode.
     *
     * @return the value of system property {@value #MAX_OPEN_FILES_PROPERTY} if set, and
     *         {@value #MAX_OPEN_FILES_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingConfig#maxOpenFiles()
     */
    public static int defaultMaxOpenFiles() {
        return intProperty(MAX_OPEN_FILES_PROPERTY, MappingValidations::validateMaxOpenFiles, MAX_OPEN_FILES_DEFAULT);
    }

    /**
     * Returns the default number of files to create ahead in roll-files mode.
     *
     * @return the value of system property {@value #FILES_TO_CREATE_AHEAD_PROPERTY} if set, and
     *         {@value #FILES_TO_CREATE_AHEAD_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingConfig#filesToCreateAhead()
     */
    public static int defaultFilesToCreateAhead() {
        return intProperty(FILES_TO_CREATE_AHEAD_PROPERTY, MappingValidations::validateFilesToCreateAhead, FILES_TO_CREATE_AHEAD_DEFAULT);
    }

    /**
     * Returns the default file initialiser. An initialiser class given by system property is instantiated once and
     * reused while the property value is unchanged.
     *
     * @return the initialiser given by system property {@value #FILE_INITIALISER_PROPERTY} if set, and by
     *         {@link #FILE_INITIALISER_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid, or the initialiser class cannot be
     *                                  instantiated
     * @see MappingConfig#fileInitialiser()
     */
    public static FileInitialiser defaultFileInitialiser() {
        return namedOrClassInstanceProperty(FILE_INITIALISER_PROPERTY, FileInitialiser.class, FILE_INITIALISER_DEFAULT,
                StandardFileInitialiser::byName, FILE_INITIALISER_INSTANCE);
    }

    /**
     * Returns how the file initialiser {@link FileInitialiser#ZERO} fills new file space, read when a file mapper is
     * created.
     *
     * @return the zero fill mode named by system property {@value #ZERO_FILL_PROPERTY} if set, and
     *         {@link #ZERO_FILL_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is not a {@link ZeroFillMode} constant name
     */
    public static ZeroFillMode defaultZeroFillMode() {
        return enumProperty(ZERO_FILL_PROPERTY, ZeroFillMode.class, ZERO_FILL_DEFAULT);
    }

    /**
     * Returns how mapping ahead pre-touches the pages of a region, read when a file mapper is created.
     *
     * @return the pre-touch mode named by system property {@value #PRE_TOUCH_PROPERTY} if set, and
     *         {@link #PRE_TOUCH_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is not a {@link PreTouchMode} constant name
     */
    public static PreTouchMode defaultPreTouchMode() {
        return enumProperty(PRE_TOUCH_PROPERTY, PreTouchMode.class, PRE_TOUCH_DEFAULT);
    }

    /**
     * Returns how mapping ahead touches pages, read when a run-ahead region mapper is created; prototype.
     *
     * @return {@value #TOUCH_AHEAD_WHOLE}, {@value #TOUCH_AHEAD_NONE}, {@value #TOUCH_AHEAD_AUTO},
     *         {@value #TOUCH_AHEAD_RATE_PEAK}, {@value #TOUCH_AHEAD_RATE_EMA} or a positive
     *         number of bytes, from system property {@value #TOUCH_AHEAD_PROPERTY} if set, upper case, and
     *         {@link #TOUCH_AHEAD_DEFAULT} otherwise; 0 bytes is {@value #TOUCH_AHEAD_WHOLE}
     * @throws IllegalArgumentException if the system property value is none of them
     */
    public static String defaultTouchAhead() {
        final String value = System.getProperty(TOUCH_AHEAD_PROPERTY, TOUCH_AHEAD_DEFAULT).trim()
                .toUpperCase(Locale.ROOT);
        if (TOUCH_AHEAD_WHOLE.equals(value) || TOUCH_AHEAD_NONE.equals(value) || TOUCH_AHEAD_AUTO.equals(value) ||
                TOUCH_AHEAD_RATE_PEAK.equals(value) || TOUCH_AHEAD_RATE_EMA.equals(value)) {
            return value;
        }
        try {
            final int bytes = Integer.parseInt(value);
            if (bytes >= 0) {
                return bytes == 0 ? TOUCH_AHEAD_WHOLE : value;
            }
        } catch (final NumberFormatException e) {
            //invalid, thrown below
        }
        throw new IllegalArgumentException("Invalid value for system property " + TOUCH_AHEAD_PROPERTY + ": " + value);
    }

    /**
     * Returns the min distance in bytes of adaptive touch-ahead; prototype.
     *
     * @return the value of system property {@value #TOUCH_AHEAD_MIN_PROPERTY} if set, else
     *         {@link #TOUCH_AHEAD_MIN_DEFAULT}
     */
    public static int defaultTouchAheadMin() {
        return intProperty(TOUCH_AHEAD_MIN_PROPERTY, MappingValidations::validateTouchAhead, TOUCH_AHEAD_MIN_DEFAULT);
    }

    /**
     * Returns the max distance in bytes of adaptive touch-ahead, 0 for the mapping size; prototype.
     *
     * @return the value of system property {@value #TOUCH_AHEAD_MAX_PROPERTY} if set, else
     *         {@link #TOUCH_AHEAD_MAX_DEFAULT}
     */
    public static int defaultTouchAheadMax() {
        return intProperty(TOUCH_AHEAD_MAX_PROPERTY, MappingValidations::validateTouchAhead, TOUCH_AHEAD_MAX_DEFAULT);
    }

    /**
     * Returns the factor of adaptive touch-ahead applied to the peak progress; prototype.
     *
     * @return the value of system property {@value #TOUCH_AHEAD_FACTOR_PROPERTY} if set, else
     *         {@link #TOUCH_AHEAD_FACTOR_DEFAULT}
     */
    public static int defaultTouchAheadFactor() {
        return intProperty(TOUCH_AHEAD_FACTOR_PROPERTY, MappingValidations::validateTouchAhead,
                TOUCH_AHEAD_FACTOR_DEFAULT);
    }

    /**
     * Returns the decay of the peak progress of adaptive touch-ahead per round, as a shift; prototype.
     *
     * @return the value of system property {@value #TOUCH_AHEAD_DECAY_SHIFT_PROPERTY} if set, else
     *         {@link #TOUCH_AHEAD_DECAY_SHIFT_DEFAULT}
     */
    public static int defaultTouchAheadDecayShift() {
        return intProperty(TOUCH_AHEAD_DECAY_SHIFT_PROPERTY, MappingValidations::validateTouchAhead,
                TOUCH_AHEAD_DECAY_SHIFT_DEFAULT);
    }

    /**
     * Returns the most bytes touched ahead per round, 0 for no limit; prototype.
     *
     * @return the value of system property {@value #TOUCH_AHEAD_CHUNK_PROPERTY} if set, else
     *         {@link #TOUCH_AHEAD_CHUNK_DEFAULT}
     */
    public static int defaultTouchAheadChunk() {
        return intProperty(TOUCH_AHEAD_CHUNK_PROPERTY, MappingValidations::validateTouchAhead,
                TOUCH_AHEAD_CHUNK_DEFAULT);
    }

    /**
     * Returns the lead time in microseconds of rate-based touch-ahead; prototype.
     *
     * @return the value of system property {@value #TOUCH_AHEAD_LEAD_MICROS_PROPERTY} if set, else
     *         {@link #TOUCH_AHEAD_LEAD_MICROS_DEFAULT}
     */
    public static int defaultTouchAheadLeadMicros() {
        return intProperty(TOUCH_AHEAD_LEAD_MICROS_PROPERTY, MappingValidations::validateTouchAhead,
                TOUCH_AHEAD_LEAD_MICROS_DEFAULT);
    }

    /**
     * Returns the half-life in microseconds of the peak and average rate of rate-based touch-ahead; prototype.
     *
     * @return the value of system property {@value #TOUCH_AHEAD_HALF_LIFE_MICROS_PROPERTY} if set, else
     *         {@link #TOUCH_AHEAD_HALF_LIFE_MICROS_DEFAULT}
     */
    public static int defaultTouchAheadHalfLifeMicros() {
        return intProperty(TOUCH_AHEAD_HALF_LIFE_MICROS_PROPERTY, MappingValidations::validateTouchAhead,
                TOUCH_AHEAD_HALF_LIFE_MICROS_DEFAULT);
    }

    /**
     * Returns the default region size.
     *
     * @return the value of system property {@value #REGION_SIZE_PROPERTY} if set, and {@link #REGION_SIZE_DEFAULT}
     *         otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingConfig#regionSize()
     */
    public static int defaultRegionSize() {
        return intProperty(REGION_SIZE_PROPERTY, MappingValidations::validateRegionSize, REGION_SIZE_DEFAULT);
    }

    /**
     * Returns the overlap size chosen for a mapping configured with {@link MappingConfig#OVERLAP_SIZE_AUTO} anywhere
     * but on {@code hugetlbfs}, where it is 0; a configuration leaves the overlap size to AUTO unless set through
     * {@link MappingConfigurator#overlapSize(int)}, see {@link MappingConfig#overlapSize()}.
     *
     * @return the value of system property {@value #OVERLAP_SIZE_PROPERTY} if set, and {@link #OVERLAP_SIZE_DEFAULT}
     *         otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingConfig#overlapSize()
     */
    public static int defaultOverlapSize() {
        return intProperty(OVERLAP_SIZE_PROPERTY, MappingValidations::validateOverlapSize, OVERLAP_SIZE_DEFAULT);
    }

    /**
     * Returns the initial size of a {@link org.tools4j.mmap.mapping.api.MappingPool MappingPool} created via
     * {@link org.tools4j.mmap.mapping.api.Mappings Mappings} without explicit pool size, a capacity hint for the
     * expected number of mappings acquired from the pool. This is a pool parameter and hence not part of
     * {@link MappingConfig}.
     *
     * @return the value of system property {@value #INITIAL_MAPPING_POOL_SIZE_PROPERTY} if set, and
     *         {@value #INITIAL_MAPPING_POOL_SIZE_DEFAULT} otherwise
     */
    public static int defaultInitialMappingPoolSize() {
        return intProperty(INITIAL_MAPPING_POOL_SIZE_PROPERTY, MappingValidations::validateInitialPoolSize, INITIAL_MAPPING_POOL_SIZE_DEFAULT);
    }

    /**
     * Returns the default ring cache size for mapped regions.
     *
     * @return the value of system property {@value #REGION_CACHE_SIZE_PROPERTY} if set, and
     *         {@value #REGION_CACHE_SIZE_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingStrategyConfig#cacheSize()
     */
    public static int defaultRegionCacheSize() {
        return intProperty(REGION_CACHE_SIZE_PROPERTY, MappingValidations::validateRegionCacheSize, REGION_CACHE_SIZE_DEFAULT);
    }

    /**
     * Returns the default LRU cache size for mapped regions.
     *
     * @return the value of system property {@value #REGION_LRU_CACHE_SIZE_PROPERTY} if set, and
     *         {@value #REGION_LRU_CACHE_SIZE_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingStrategyConfig#lruCacheSize()
     */
    public static int defaultRegionLruCacheSize() {
        return intProperty(REGION_LRU_CACHE_SIZE_PROPERTY, MappingValidations::validateRegionLruCacheSize, REGION_LRU_CACHE_SIZE_DEFAULT);
    }

    /**
     * Returns the default defer-unmapping flag.
     *
     * @return the value of system property {@value #DEFER_UNMAPPING_PROPERTY} if set, and
     *         {@value #DEFER_UNMAPPING_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingStrategyConfig#deferUnmapping()
     */
    public static boolean defaultDeferUnmapping() {
        return booleanProperty(DEFER_UNMAPPING_PROPERTY, DEFER_UNMAPPING_DEFAULT);
    }

    /**
     * Returns the default async-mapping flag.
     *
     * @return the value of system property {@value #ASYNC_MAPPING_PROPERTY} if set, and {@value #ASYNC_MAPPING_DEFAULT}
     *         otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingStrategyConfig#asyncMapping()
     */
    public static boolean defaultAsyncMapping() {
        return booleanProperty(ASYNC_MAPPING_PROPERTY, ASYNC_MAPPING_DEFAULT);
    }

    /**
     * Returns the default async-unmapping flag.
     *
     * @return the value of system property {@value #ASYNC_UNMAPPING_PROPERTY} if set, and
     *         {@value #ASYNC_UNMAPPING_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see MappingStrategyConfig#asyncUnmapping()
     */
    public static boolean defaultAsyncUnmapping() {
        return booleanProperty(ASYNC_UNMAPPING_PROPERTY, ASYNC_UNMAPPING_DEFAULT);
    }

    /**
     * Returns the default number of regions to map ahead.
     *
     * @return the value of system property {@value #REGIONS_TO_MAP_AHEAD_PROPERTY} if set, and
     *         {@value #REGIONS_TO_MAP_AHEAD_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see AsyncMappingConfig#regionsToMapAhead()
     */
    public static int defaultRegionsToMapAhead() {
        return intProperty(REGIONS_TO_MAP_AHEAD_PROPERTY, MappingValidations::validateRegionsToMapAhead, REGIONS_TO_MAP_AHEAD_DEFAULT);
    }

    /**
     * Returns the default ahead-mapping cache size.
     *
     * @return the value of system property {@value #AHEAD_MAPPING_CACHE_SIZE_PROPERTY} if set, and
     *         {@value #AHEAD_MAPPING_CACHE_SIZE_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see AsyncMappingConfig#aheadMappingCacheSize()
     */
    public static int defaultAheadMappingCacheSize() {
        return intProperty(AHEAD_MAPPING_CACHE_SIZE_PROPERTY, MappingValidations::validateAheadMappingCacheSize, AHEAD_MAPPING_CACHE_SIZE_DEFAULT);
    }

    /**
     * Returns the default close timeout of ahead-mapping tasks.
     *
     * @return the close timeout in nanoseconds given by system property {@value #MAPPING_CLOSE_TIMEOUT_PROPERTY} if
     *         set, and {@link #MAPPING_CLOSE_TIMEOUT_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see AsyncMappingConfig#closeTimeoutNanos()
     */
    public static long defaultMappingCloseTimeoutNanos() {
        return durationNanosProperty(MAPPING_CLOSE_TIMEOUT_PROPERTY, MappingValidations::validateCloseTimeout,
                MAPPING_CLOSE_TIMEOUT_DEFAULT);
    }

    /**
     * Returns the default close timeout of unmapping tasks.
     *
     * @return the close timeout in nanoseconds given by system property {@value #UNMAPPING_CLOSE_TIMEOUT_PROPERTY} if
     *         set, and {@link #UNMAPPING_CLOSE_TIMEOUT_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see AsyncUnmappingConfig#closeTimeoutNanos()
     */
    public static long defaultUnmappingCloseTimeoutNanos() {
        return durationNanosProperty(UNMAPPING_CLOSE_TIMEOUT_PROPERTY, MappingValidations::validateCloseTimeout,
                UNMAPPING_CLOSE_TIMEOUT_DEFAULT);
    }

    /**
     * Returns the default unmapping cache size.
     *
     * @return the value of system property {@value #UNMAPPING_CACHE_SIZE_PROPERTY} if set, and
     *         {@value #UNMAPPING_CACHE_SIZE_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see AsyncUnmappingConfig#unmappingCacheSize()
     */
    public static int defaultUnmappingCacheSize() {
        return intProperty(UNMAPPING_CACHE_SIZE_PROPERTY, MappingValidations::validateUnmappingCacheSize, UNMAPPING_CACHE_SIZE_DEFAULT);
    }

    /**
     * Returns the idler of mapping runtimes created by default, shared by all of them.
     *
     * @return the idler of the idle mode or class given by system property {@value #MAPPING_RUNTIME_IDLER_PROPERTY}
     *         if set, and of {@link #MAPPING_RUNTIME_IDLER_DEFAULT} otherwise
     * @throws IllegalArgumentException if the idler class cannot be instantiated or is not an idler
     * @see org.tools4j.mmap.mapping.api.AsyncRuntimeInstances
     */
    public static Idler defaultMappingRuntimeIdler() {
        return idlerProperty(MAPPING_RUNTIME_IDLER_PROPERTY, MAPPING_RUNTIME_IDLER_DEFAULT,
                MAPPING_RUNTIME_IDLER_INSTANCE);
    }

    /**
     * Returns the idler of unmapping runtimes created by default, shared by all of them.
     *
     * @return the idler of the idle mode or class given by system property {@value #UNMAPPING_RUNTIME_IDLER_PROPERTY}
     *         if set, and of {@link #UNMAPPING_RUNTIME_IDLER_DEFAULT} otherwise
     * @throws IllegalArgumentException if the idler class cannot be instantiated or is not an idler
     * @see org.tools4j.mmap.mapping.api.AsyncRuntimeInstances
     */
    public static Idler defaultUnmappingRuntimeIdler() {
        return idlerProperty(UNMAPPING_RUNTIME_IDLER_PROPERTY, UNMAPPING_RUNTIME_IDLER_DEFAULT,
                UNMAPPING_RUNTIME_IDLER_INSTANCE);
    }

    private static Idler idlerProperty(final String propertyName,
                                       final IdleMode defaultMode,
                                       final AtomicReference<PropertyInstance> instance) {
        return namedOrClassInstanceProperty(propertyName, Idler.class, defaultMode.name(),
                MappingConfigurations::idlerForName, instance);
    }

    private static Idler idlerForName(final String name) {
        final IdleMode mode = IdleMode.forName(name);
        return mode != null ? mode.idler() : null;
    }

    /**
     * Returns the factory for threads of mapping runtimes created by default, pinning them to CPUs if configured. The
     * thread factory is created once and reused while the property value is unchanged, so that every new mapping
     * runtime thread is pinned to a CPU not in use by another one.
     *
     * @return the thread factory for the CPUs given by system property {@value #MAPPING_RUNTIME_CPUS_PROPERTY} if
     *         set, and {@value #MAPPING_RUNTIME_CPUS_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid
     * @see org.tools4j.mmap.mapping.api.AsyncRuntimeInstances
     */
    public static ThreadFactory defaultMappingRuntimeThreadFactory() {
        final String propVal = System.getProperty(MAPPING_RUNTIME_CPUS_PROPERTY, MAPPING_RUNTIME_CPUS_DEFAULT).trim();
        if (propVal.equalsIgnoreCase(MAPPING_RUNTIME_CPUS_NONE)) {
            return AsyncRuntimeImpl.DEFAULT_THREAD_FACTORY;
        }
        return instanceProperty(propVal, ThreadFactory.class, MAPPING_RUNTIME_THREAD_FACTORY_INSTANCE,
                value -> mappingRuntimeThreadFactory(MAPPING_RUNTIME_CPUS_PROPERTY, value));
    }

    private static ThreadFactory mappingRuntimeThreadFactory(final String propName, final String propVal) {
        try {
            return CpuPinning.threadFactory(MAPPING_RUNTIME_THREAD_NAME_PREFIX, true, CpuLists.parse(propVal),
                    CoreConfigurations.defaultErrorListener());
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid value for system property: " + propName + "=" + propVal +
                    ", expected " + MAPPING_RUNTIME_CPUS_NONE + " or a CPU list such as 4-7, 0,2,4,6 or 4-", e);
        }
    }

    /**
     * Returns the sharing policy of the default mapping runtime.
     *
     * @return the sharing policy named by system property {@value #MAPPING_RUNTIME_SHARING_POLICY_PROPERTY} if set,
     *         and {@link #MAPPING_RUNTIME_SHARING_POLICY_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is not a {@link SharingPolicy} constant name
     */
    public static SharingPolicy defaultMappingRuntimeSharingPolicy() {
        return enumProperty(MAPPING_RUNTIME_SHARING_POLICY_PROPERTY, SharingPolicy.class,
                MAPPING_RUNTIME_SHARING_POLICY_DEFAULT);
    }

    /**
     * Returns the sharing policy of the default unmapping runtime.
     *
     * @return the sharing policy named by system property {@value #UNMAPPING_RUNTIME_SHARING_POLICY_PROPERTY} if set,
     *         and {@link #UNMAPPING_RUNTIME_SHARING_POLICY_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is not a {@link SharingPolicy} constant name
     */
    public static SharingPolicy defaultUnmappingRuntimeSharingPolicy() {
        return enumProperty(UNMAPPING_RUNTIME_SHARING_POLICY_PROPERTY, SharingPolicy.class,
                UNMAPPING_RUNTIME_SHARING_POLICY_DEFAULT);
    }

    /**
     * Returns the default lifecycle listener, also used by the shared async runtimes. The logging listeners log
     * lifecycle events at the given level to SLF4J if present on the class path, and to
     * {@link java.util.logging java.util.logging} otherwise. A listener class given by system property is instantiated
     * once and reused while the property value is unchanged.
     *
     * @return the listener given by system property {@value #LIFECYCLE_LISTENER_PROPERTY} if set, and by
     *         {@link #LIFECYCLE_LISTENER_DEFAULT} otherwise
     * @throws IllegalArgumentException if the system property value is invalid, or the listener class cannot be
     *                                  instantiated
     */
    public static LifecycleListener defaultLifecycleListener() {
        return namedOrClassInstanceProperty(LIFECYCLE_LISTENER_PROPERTY, LifecycleListener.class, LIFECYCLE_LISTENER_DEFAULT,
                MappingConfigurations::lifecycleListenerForName, LIFECYCLE_LISTENER_INSTANCE);
    }

    /**
     * Returns the supplier of the default mapping runtime, provided by
     * {@link AsyncRuntimeInstances#mappingRuntimeSupplier(SharingPolicy)} for the
     * {@linkplain #defaultMappingRuntimeSharingPolicy() default sharing policy}.
     *
     * @return the supplier of the default mapping runtime
     * @throws IllegalArgumentException if the sharing policy system property value is invalid
     */
    public static Supplier<? extends AsyncRuntime> defaultMappingRuntimeSupplier() {
        return AsyncRuntimeInstances.mappingRuntimeSupplier(defaultMappingRuntimeSharingPolicy());
    }

    /**
     * Returns the supplier of the default unmapping runtime, provided by
     * {@link AsyncRuntimeInstances#unmappingRuntimeSupplier(SharingPolicy)} for the
     * {@linkplain #defaultUnmappingRuntimeSharingPolicy() default sharing policy}.
     *
     * @return the supplier of the default unmapping runtime
     * @throws IllegalArgumentException if the sharing policy system property value is invalid
     */
    public static Supplier<? extends AsyncRuntime> defaultUnmappingRuntimeSupplier() {
        return AsyncRuntimeInstances.unmappingRuntimeSupplier(defaultUnmappingRuntimeSharingPolicy());
    }

    /**
     * Returns the lifecycle listener for a name accepted by the lifecycle listener property, also accepted by the queue
     * module's lifecycle listener property.
     *
     * @param name the name, {@value #LOG_DEBUG_LISTENER}, {@value #LOG_INFO_LISTENER}, {@value #LOG_WARN_LISTENER} or
     *             {@value #NO_OP_LISTENER}
     * @return the listener for the name, or null if it is not the name of a listener
     */
    public static LifecycleListener lifecycleListenerForName(final String name) {
        if (name == null) {
            return null;
        }
        return switch (name) {
            case LOG_DEBUG_LISTENER -> LoggingLifecycleListener.DEBUG;
            case LOG_INFO_LISTENER -> LOG_INFO;
            case LOG_WARN_LISTENER -> LOG_WARN;
            case NO_OP_LISTENER -> LifecycleListener.NO_OP;
            default -> null;
        };
    }
}
