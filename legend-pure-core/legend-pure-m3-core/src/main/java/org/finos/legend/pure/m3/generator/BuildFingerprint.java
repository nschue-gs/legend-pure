// Copyright 2026 Goldman Sachs
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package org.finos.legend.pure.m3.generator;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * An input fingerprint for a Pure generation goal, so the goal can be skipped when nothing it depends
 * on has changed.
 * <p>
 * Without this, the generation goals have no up-to-date check: running a build over a populated
 * {@code target/} redoes every goal in full, which is why a one-line change costs a whole build. The
 * fingerprint covers the goal's declared parameters, the module's own Pure sources, and the
 * Pure-bearing inputs on its dependency classpath.
 * <p>
 * Files are identified by path, size and last-modified time rather than by content hash. That is the
 * same basis {@code maven-compiler-plugin} uses for staleness, and it keeps the check cheap relative
 * to the multi-second graph load it is avoiding; the trade-off is that a content-preserving
 * timestamp change forces a regeneration, and a same-size same-timestamp edit would be missed.
 * <p>
 * The marker file lives under {@code target/} (not {@code target/classes}), so it is never packaged
 * into the artifact, and {@code mvn clean} necessarily discards it — a clean build therefore always
 * regenerates.
 */
public final class BuildFingerprint
{
    /**
     * Directory and jar entries on a dependency classpath are scanned only for the files that are
     * actually Pure inputs, rather than in full — a reactor module's {@code target/classes} also holds
     * the large generated-class corpus, which is output, not input.
     * <p>
     * The suffix list is what keeps input and output apart inside a single directory. {@code
     * build-pure-compiled-jar} reads its module's own {@code target/classes} (its {@code .pure} sources
     * are copied there by {@code process-resources}, and the {@code .par} is written there by
     * {@code build-pure-jar}) while writing {@code .class}, {@code .pmf} and {@code .pbr} to the same
     * place. Matching only on these three suffixes includes the former and excludes the latter, so no
     * path-based exclusion is needed for that goal — and, importantly, the fingerprint still sees an
     * edit to the module's own Pure source.
     */
    private static final String[] PURE_INPUT_SUFFIXES = {".pure", ".par", ".definition.json"};

    private BuildFingerprint()
    {
    }

    public static Builder builder()
    {
        return new Builder();
    }

    public static final class Builder
    {
        private final SortedSet<String> lines = new TreeSet<>();

        private Builder()
        {
        }

        /**
         * Record a scalar input, typically a mojo parameter value.
         */
        public Builder add(String key, Object value)
        {
            this.lines.add("p\t" + key + '\t' + value);
            return this;
        }

        /**
         * Record every file under a root directory. Used for a module's own Pure sources.
         */
        public Builder addFileTree(String key, File root)
        {
            if ((root == null) || !root.exists())
            {
                this.lines.add("t\t" + key + "\t<absent>");
                return this;
            }
            Path base = root.toPath();
            if (Files.isRegularFile(base))
            {
                this.lines.add("t\t" + key + '\t' + stamp(null, base));
                return this;
            }
            try (Stream<Path> walk = Files.walk(base))
            {
                walk.filter(Files::isRegularFile).forEach(p -> this.lines.add("t\t" + key + '\t' + stamp(base, p)));
            }
            catch (IOException e)
            {
                throw new UncheckedIOException("Error fingerprinting " + root, e);
            }
            return this;
        }

        /**
         * Record the Pure-bearing inputs on a dependency classpath: jars whole, directories filtered
         * to {@link #PURE_INPUT_SUFFIXES}.
         */
        public Builder addClasspathPureInputs(String key, URL[] urls)
        {
            return addClasspathPureInputs(key, urls, (File[]) null);
        }

        /**
         * As {@link #addClasspathPureInputs(String, URL[])}, but ignoring the given directories.
         * <p>
         * The module's own output directories <em>must</em> be excluded. A goal's dependency classpath
         * begins with {@code target/classes}, which is also where it writes its {@code .par} files — so
         * including it would fold the goal's own output into its input fingerprint and the check could
         * never match twice in a row.
         */
        public Builder addClasspathPureInputs(String key, URL[] urls, File... exclude)
        {
            if (urls == null)
            {
                return this;
            }
            SortedSet<String> excluded = new TreeSet<>();
            if (exclude != null)
            {
                for (File file : exclude)
                {
                    if (file != null)
                    {
                        excluded.add(canonicalPath(file.toPath()));
                    }
                }
            }
            for (URL url : urls)
            {
                Path path;
                try
                {
                    path = Paths.get(url.toURI());
                }
                catch (URISyntaxException | IllegalArgumentException e)
                {
                    // Not a local path (unlikely on a resolved classpath); record it verbatim so a
                    // change of entry is still visible.
                    this.lines.add("c\t" + key + '\t' + url);
                    continue;
                }
                if (excluded.contains(canonicalPath(path)))
                {
                    continue;
                }
                if (Files.isDirectory(path))
                {
                    try (Stream<Path> walk = Files.walk(path))
                    {
                        walk.filter(Files::isRegularFile)
                                .filter(BuildFingerprint::isPureInput)
                                .forEach(p -> this.lines.add("c\t" + key + '\t' + stamp(path.getParent() == null ? path : path.getParent(), p)));
                    }
                    catch (IOException e)
                    {
                        throw new UncheckedIOException("Error fingerprinting classpath directory " + path, e);
                    }
                }
                else if (Files.isRegularFile(path))
                {
                    addJarPureInputs(key, path);
                }
                else
                {
                    this.lines.add("c\t" + key + '\t' + path + "\t<absent>");
                }
            }
            return this;
        }

        /**
         * The individual input records behind {@link #compute()}, in canonical order. Intended for
         * diagnosing why a fingerprint changed between two runs.
         */
        public SortedSet<String> lines()
        {
            return java.util.Collections.unmodifiableSortedSet(this.lines);
        }

        /**
         * Stamp only the Pure inputs held <em>inside</em> a jar, by entry name, size and CRC read from
         * the zip index — no decompression.
         * <p>
         * Stamping the jar file itself does not work: a reactor build rebuilds its own upstream jars on
         * every run and their bytes are not reproducible (observed: {@code legend-pure-m3-core}'s jar
         * differing by 361 bytes between two builds of unchanged sources). Since these goals consume
         * only the PARs and repository definitions from upstream, keying on those makes the fingerprint
         * stable without requiring the whole build to be reproducible.
         */
        private void addJarPureInputs(String key, Path jar)
        {
            String jarName = jar.getFileName().toString();
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile()))
            {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
                boolean any = false;
                while (entries.hasMoreElements())
                {
                    java.util.zip.ZipEntry entry = entries.nextElement();
                    if (!entry.isDirectory() && isPureInput(Paths.get(entry.getName())))
                    {
                        any = true;
                        this.lines.add("j\t" + key + '\t' + jarName + '!' + entry.getName()
                                + '\t' + entry.getSize() + '\t' + entry.getCrc());
                    }
                }
                if (!any)
                {
                    // Record presence so adding or removing a jar is still visible, without keying on
                    // its non-reproducible bytes.
                    this.lines.add("j\t" + key + '\t' + jarName + "\t<no-pure-inputs>");
                }
            }
            catch (IOException e)
            {
                // Not a readable archive; fall back to identifying it by name only.
                this.lines.add("j\t" + key + '\t' + jarName + "\t<unreadable>");
            }
        }

        public String compute()
        {
            MessageDigest digest;
            try
            {
                digest = MessageDigest.getInstance("SHA-256");
            }
            catch (NoSuchAlgorithmException e)
            {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
            for (String line : this.lines)
            {
                digest.update(line.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest.digest())
            {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        }
    }

    /**
     * Canonical form for comparing paths, falling back to the absolute path if the file cannot be
     * resolved (an excluded directory need not exist yet).
     */
    private static String canonicalPath(Path path)
    {
        try
        {
            return path.toRealPath().toString();
        }
        catch (IOException e)
        {
            return path.toAbsolutePath().normalize().toString();
        }
    }

    private static boolean isPureInput(Path path)
    {
        String name = path.getFileName().toString();
        for (String suffix : PURE_INPUT_SUFFIXES)
        {
            if (name.endsWith(suffix))
            {
                return true;
            }
        }
        return false;
    }

    private static String stamp(Path base, Path file)
    {
        String id = ((base == null) ? file : base.relativize(file)).toString();
        try
        {
            return id + '\t' + Files.size(file) + '\t' + Files.getLastModifiedTime(file).toMillis();
        }
        catch (IOException e)
        {
            throw new UncheckedIOException("Error reading attributes of " + file, e);
        }
    }

    /**
     * Whether a previous run recorded this exact fingerprint and all of the outputs it declared are
     * still present. A missing output forces a rerun even when the inputs are unchanged.
     */
    public static boolean isUpToDate(File marker, String fingerprint)
    {
        if ((marker == null) || !marker.isFile())
        {
            return false;
        }
        List<String> lines;
        try
        {
            lines = Files.readAllLines(marker.toPath(), StandardCharsets.UTF_8);
        }
        catch (IOException e)
        {
            return false;
        }
        if (lines.isEmpty() || !lines.get(0).equals(fingerprint))
        {
            return false;
        }
        for (String output : lines.subList(1, lines.size()))
        {
            if (!output.isEmpty() && !new File(output).exists())
            {
                return false;
            }
        }
        return true;
    }

    /**
     * Record the fingerprint and the outputs the goal produced, so a later run can both compare
     * inputs and confirm the outputs survive.
     */
    public static void writeMarker(File marker, String fingerprint, Collection<File> outputs)
    {
        List<String> lines = new ArrayList<>();
        lines.add(fingerprint);
        if (outputs != null)
        {
            SortedSet<String> sorted = new TreeSet<>();
            outputs.forEach(f -> sorted.add(f.getAbsolutePath()));
            lines.addAll(sorted);
        }
        try
        {
            File parent = marker.getParentFile();
            if (parent != null)
            {
                Files.createDirectories(parent.toPath());
            }
            Files.write(marker.toPath(), lines, StandardCharsets.UTF_8);
        }
        catch (IOException e)
        {
            throw new UncheckedIOException("Error writing build fingerprint to " + marker, e);
        }
    }

    /**
     * The files a goal produced, for {@link #writeMarker}.
     */
    public static List<File> filesMatching(File directory, String suffix)
    {
        List<File> found = new ArrayList<>();
        File[] children = (directory == null) ? null : directory.listFiles();
        if (children != null)
        {
            for (File child : children)
            {
                if (child.isFile() && child.getName().endsWith(suffix))
                {
                    found.add(child);
                }
            }
        }
        return found;
    }
}
