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
package org.tools4j.mmap.mapping.impl;

import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.MappingConfigurator;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;
import static org.tools4j.mmap.mapping.impl.MappingStrategyConfigDefaults.MAPPING_STRATEGY_CONFIG_DEFAULTS;

/**
 * Unit test for {@link MappingConfiguratorImpl} value resolution: own value, then defaults, then system defaults.
 */
class MappingConfiguratorImplTest {

    private static final long FILE_SIZE = 4 * REGION_SIZE_GRANULARITY;
    private static final int REGION_SIZE = 2 * (int) REGION_SIZE_GRANULARITY;

    /** Defaults returning the "unset" sentinel for every value, forcing fallback to system defaults */
    private static final MappingConfig UNSET_DEFAULTS = new MappingConfig() {
        @Override
        public long minFileSize() {
            return -1;
        }

        @Override
        public long maxFileSize() {
            return 0;
        }

        @Override
        public int regionSize() {
            return 0;
        }

        @Override
        public int overlapSize() {
            return -1;
        }

        @Override
        public boolean expandFile() {
            return false;
        }

        @Override
        public boolean rollFiles() {
            return false;
        }

        @Override
        public int maxOpenFiles() {
            return -1;
        }

        @Override
        public int filesToCreateAhead() {
            return -1;
        }

        @Override
        public FileInitialiser fileInitialiser() {
            return null;
        }

        @Override
        public MappingStrategyConfig mappingStrategy() {
            return null;
        }

        @Override
        public LifecycleListener lifecycleListener() {
            return null;
        }

        @Override
        public ErrorListener errorListener() {
            return null;
        }

        @Override
        public MappingConfig toImmutableConfig() {
            return this;
        }

        @Override
        public String toString() {
            return "UNSET_DEFAULTS";
        }
    };

    @Test
    void unsetDefaultsFallBackToSystemDefaults() {
        final MappingConfigurator config = MappingConfigurator.configure(UNSET_DEFAULTS);
        assertEquals(MappingConfigurations.defaultMinFileSize(), config.minFileSize());
        assertEquals(MappingConfigurations.defaultMaxFileSize(), config.maxFileSize());
        assertEquals(MappingConfigurations.defaultRegionSize(), config.regionSize());
        assertEquals(MappingConfig.OVERLAP_SIZE_AUTO, config.overlapSize());
        assertEquals(MappingConfigurations.defaultMaxOpenFiles(), config.maxOpenFiles());
        assertEquals(MappingConfigurations.defaultFilesToCreateAhead(), config.filesToCreateAhead());
        assertSame(MappingConfigurations.defaultFileInitialiser(), config.fileInitialiser());
        assertSame(MAPPING_STRATEGY_CONFIG_DEFAULTS, config.mappingStrategy());
        assertSame(MappingConfigurations.defaultLifecycleListener(), config.lifecycleListener());
        assertSame(CoreConfigurations.defaultErrorListener(), config.errorListener());
    }

    @Test
    void valuesAreResolvedFromDefaults() {
        final MappingConfig defaults = MappingConfigurator.configure()
                .minFileSize(FILE_SIZE).maxFileSize(2 * FILE_SIZE).regionSize(REGION_SIZE)
                .overlapSize((int) REGION_SIZE_GRANULARITY).expandFile(true).rollFiles(false).maxOpenFiles(7)
                .filesToCreateAhead(2).fileInitialiser(FileInitialiser.ZERO)
                .mappingStrategy(MappingStrategyConfig.getDefaultSync())
                .lifecycleListener(LifecycleListener.NO_OP).errorListener(ErrorListener.NO_OP);
        final MappingConfigurator config = MappingConfigurator.configure(defaults);
        assertEquals(FILE_SIZE, config.minFileSize());
        assertEquals(2 * FILE_SIZE, config.maxFileSize());
        assertEquals(REGION_SIZE, config.regionSize());
        assertEquals(REGION_SIZE_GRANULARITY, config.overlapSize());
        assertTrue(config.expandFile());
        assertFalse(config.rollFiles());
        assertEquals(7, config.maxOpenFiles());
        assertEquals(2, config.filesToCreateAhead());
        assertSame(FileInitialiser.ZERO, config.fileInitialiser());
        assertSame(MappingStrategyConfig.getDefaultSync(), config.mappingStrategy());
        assertSame(LifecycleListener.NO_OP, config.lifecycleListener());
        assertSame(ErrorListener.NO_OP, config.errorListener());
    }

    @Test
    void explicitValuesOverrideDefaults() {
        final MappingConfig defaults = MappingConfigurator.configure()
                .minFileSize(FILE_SIZE).regionSize(REGION_SIZE).overlapSize(REGION_SIZE).rollFiles(true).maxOpenFiles(7)
                .filesToCreateAhead(2).fileInitialiser(FileInitialiser.MINUS_ONE);
        final MappingConfigurator config = MappingConfigurator.configure(defaults)
                .minFileSize(0).regionSize(2 * REGION_SIZE).overlapSize(0).rollFiles(false).maxOpenFiles(1)
                .filesToCreateAhead(0).fileInitialiser(FileInitialiser.LAZY);
        assertEquals(0, config.minFileSize());
        assertEquals(2 * REGION_SIZE, config.regionSize());
        assertEquals(0, config.overlapSize());
        assertFalse(config.rollFiles());
        assertEquals(1, config.maxOpenFiles());
        assertEquals(0, config.filesToCreateAhead());
        assertSame(FileInitialiser.LAZY, config.fileInitialiser());
    }

    @Test
    void unsetOverlapSizeIsAutoWhateverTheRegionSize() {
        final int smallRegionSize = (int) REGION_SIZE_GRANULARITY;
        final MappingConfigurator config = MappingConfigurator.configure().regionSize(smallRegionSize);
        assertEquals(MappingConfig.OVERLAP_SIZE_AUTO, config.overlapSize());
        assertEquals(MappingConfig.OVERLAP_SIZE_AUTO, config.toImmutableConfig().overlapSize());
        assertEquals(smallRegionSize, config.overlapSize(smallRegionSize).toImmutableConfig().overlapSize());

        final MappingConfig defaults = MappingConfigurator.configure().regionSize(REGION_SIZE).overlapSize(REGION_SIZE);
        assertEquals(REGION_SIZE, MappingConfigurator.configure(defaults).regionSize(smallRegionSize).overlapSize(),
                "overlap of defaults not limited to own region size");
    }

    @Test
    void overlapSizeSetToAutoOverridesDefaultsSettingOne() {
        final MappingConfig defaults = MappingConfigurator.configure().overlapSize(REGION_SIZE);
        assertEquals(REGION_SIZE, MappingConfigurator.configure(defaults).overlapSize(), "unset: from the defaults");
        assertEquals(MappingConfig.OVERLAP_SIZE_AUTO, MappingConfigurator.configure(defaults)
                .overlapSize(MappingConfig.OVERLAP_SIZE_AUTO).toImmutableConfig().overlapSize());
        assertEquals(REGION_SIZE, MappingConfigurator.configure(defaults).overlapSize(0).reset().overlapSize(),
                "reset: from the defaults again");
    }

    @Test
    void explicitOverlapSizeIsNotLimitedButRejectedIfLargerThanRegionSize() {
        final MappingConfigurator config = MappingConfigurator.configure()
                .regionSize(REGION_SIZE).overlapSize(2 * REGION_SIZE);
        assertEquals(2 * REGION_SIZE, config.overlapSize());
        assertThrows(IllegalArgumentException.class, config::toImmutableConfig);
        config.overlapSize(REGION_SIZE);
        assertEquals(REGION_SIZE, config.toImmutableConfig().overlapSize());
    }

    @Test
    void zeroMaxOpenFilesResetsToDefault() {
        final MappingConfig defaults = MappingConfigurator.configure().maxOpenFiles(7);
        final MappingConfigurator config = MappingConfigurator.configure(defaults).maxOpenFiles(2);
        assertEquals(2, config.maxOpenFiles());
        config.maxOpenFiles(0);
        assertEquals(7, config.maxOpenFiles());
    }

    @Test
    void invalidValuesAreRejected() {
        final MappingConfigurator config = MappingConfigurator.configure();
        assertThrows(IllegalArgumentException.class, () -> config.minFileSize(3));
        assertThrows(IllegalArgumentException.class, () -> config.maxFileSize(0));
        assertThrows(IllegalArgumentException.class, () -> config.regionSize(REGION_SIZE + 1));
        assertThrows(IllegalArgumentException.class, () -> config.overlapSize(-2));
        assertThrows(IllegalArgumentException.class, () -> config.overlapSize(REGION_SIZE + 1));
        assertThrows(IllegalArgumentException.class, () -> config.maxOpenFiles(-1));
        assertThrows(IllegalArgumentException.class, () -> config.filesToCreateAhead(-1));
        assertThrows(NullPointerException.class, () -> config.fileInitialiser(null));
        assertThrows(NullPointerException.class, () -> config.mappingStrategy((MappingStrategyConfig) null));
        assertThrows(NullPointerException.class, () -> config.lifecycleListener(null));
        assertThrows(NullPointerException.class, () -> config.errorListener(null));
    }

    @Test
    void resetRestoresDefaults() {
        final MappingConfig defaults = MappingConfigurator.configure().maxOpenFiles(7).filesToCreateAhead(2);
        final MappingConfigurator config = MappingConfigurator.configure(defaults)
                .maxOpenFiles(1).filesToCreateAhead(0).rollFiles(!defaults.rollFiles());
        config.reset();
        assertEquals(7, config.maxOpenFiles());
        assertEquals(2, config.filesToCreateAhead());
        assertEquals(defaults.rollFiles(), config.rollFiles());
    }

    @Test
    void toStringShowsUnresolvedValuesAndDefaults() {
        final MappingConfigurator config = MappingConfigurator.configure(UNSET_DEFAULTS);
        assertEquals("MappingConfiguratorImpl:minFileSize=-1|maxFileSize=0|regionSize=0|overlapSize=-2" +
                "|expandFile=null|rollFiles=null|maxOpenFiles=0|filesToCreateAhead=-1|fileInitialiser=null" +
                "|mappingStrategy=null" +
                "|lifecycleListener=null" +
                "|errorListener=null|defaults=UNSET_DEFAULTS",
                config.toString());
        config.maxOpenFiles(5);
        config.rollFiles();
        assertEquals("MappingConfiguratorImpl:minFileSize=-1|maxFileSize=0|regionSize=0|overlapSize=-2" +
                "|expandFile=null|rollFiles=false|maxOpenFiles=5|filesToCreateAhead=-1|fileInitialiser=null" +
                "|mappingStrategy=null" +
                "|lifecycleListener=null" +
                "|errorListener=null|defaults=UNSET_DEFAULTS",
                config.toString());
    }
}
