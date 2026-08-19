// Copyright 2023 Goldman Sachs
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

package org.finos.legend.pure.m3.generator.par;

import org.eclipse.collections.api.RichIterable;
import org.eclipse.collections.api.factory.Lists;
import org.eclipse.collections.api.factory.Sets;
import org.eclipse.collections.api.list.MutableList;
import org.eclipse.collections.api.set.MutableSet;
import org.finos.legend.pure.m3.generator.BuildFingerprint;
import org.finos.legend.pure.m3.generator.Log;
import org.finos.legend.pure.m3.generator.LogToSystemOut;
import org.finos.legend.pure.m3.serialization.filesystem.repository.CodeRepository;
import org.finos.legend.pure.m3.serialization.filesystem.repository.CodeRepositoryProviderHelper;
import org.finos.legend.pure.m3.serialization.filesystem.repository.CodeRepositorySet;
import org.finos.legend.pure.m3.serialization.grammar.Parser;
import org.finos.legend.pure.m3.serialization.grammar.m3parser.inlinedsl.InlineDSL;
import org.finos.legend.pure.m3.serialization.runtime.ParserService;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.Set;

public class PureJarGenerator
{
    /**
     * Set {@code -Dlegend.pure.incremental=true} to have {@link #main} skip a regeneration whose inputs
     * are unchanged since its last successful run. Off by default, so the generator behaves exactly as
     * before unless opted in; the same property switches on the equivalent check in the
     * {@code build-pure-jar} and {@code build-pure-compiled-jar} mojos. It is read as a JVM system
     * property, so it has to come from the Maven command line: a property declared in a POM does not
     * reach an {@code exec:java} execution.
     * <p>
     * {@code legend-pure-m3-core} generates its PAR through an {@code exec:java} execution of this class
     * rather than through {@code build-pure-jar}, because the plugin holding that goal depends on this
     * module and so cannot be used to build it. The check therefore has to be implemented here as well
     * as in the mojo -- if it were not, m3-core would regenerate its PAR on every build, rewrite the
     * {@code pure-platform.par} that every downstream Pure module carries on its classpath, and no
     * downstream module could ever be up to date either.
     */
    private static final String INCREMENTAL_PROPERTY = "legend.pure.incremental";

    /**
     * Kept in the build directory rather than the output directory, so it is never packaged into the
     * module's jar and {@code mvn clean} necessarily discards it -- a clean build always regenerates.
     */
    private static final String MARKER_NAME = "legend-pure-generate-par.inputs";

    public static void main(String[] args) throws Exception
    {
        String purePlatformVersion = args[0];
        String repositories = args[1];
        File outputDirectory = new File(args[2]);
        // Both optional, and used only by the up-to-date check: without them it declines to skip.
        File buildDirectory = (args.length > 3) ? new File(args[3]) : null;
        File sourceDirectory = (args.length > 4) ? new File(args[4]) : null;

        Log log = new LogToSystemOut();
        File marker = (buildDirectory == null) ? null : new File(buildDirectory, MARKER_NAME);
        String fingerprint = null;
        if (Boolean.getBoolean(INCREMENTAL_PROPERTY))
        {
            BuildFingerprint.Builder inputs = incrementalInputs(purePlatformVersion, repositories, outputDirectory, sourceDirectory, generationClasspath(Thread.currentThread().getContextClassLoader()));
            if ((inputs == null) || (marker == null))
            {
                log.info("  Incremental build requested, but the inputs of this PAR generation cannot be established; regenerating");
            }
            else
            {
                fingerprint = inputs.compute();
                if (Boolean.getBoolean(INCREMENTAL_PROPERTY + ".debug"))
                {
                    writeFingerprintInputs(inputs, buildDirectory, log);
                }
                if (BuildFingerprint.isUpToDate(marker, fingerprint))
                {
                    log.info("  Pure PAR generation is up to date, skipping");
                    return;
                }
            }
        }

        doGeneratePAR(Sets.mutable.with(repositories), Sets.mutable.empty(), Sets.mutable.empty(), purePlatformVersion, null, null, outputDirectory, log);

        // Reached only on success -- doGeneratePAR rethrows its failures.
        if (fingerprint != null)
        {
            BuildFingerprint.writeMarker(marker, fingerprint, BuildFingerprint.filesMatching(outputDirectory, ".par"));
        }
    }

    /**
     * The inputs of a PAR generation run, or null when they cannot be established -- in which case the
     * caller must regenerate rather than risk a wrong skip.
     * <p>
     * This mirrors what the {@code build-pure-jar} mojo fingerprints: the generation parameters, the
     * module's own Pure sources, and the Pure-bearing entries on the generation classpath.
     * {@code outputDirectory} is on that classpath and is where this run writes its PARs, so it is
     * excluded from the scan -- folding a run's own output into its input fingerprint would stop the
     * check ever matching twice in a row.
     * <p>
     * A missing source directory is not read as "this module has no Pure sources". For m3-core those
     * sources are the whole point of the fingerprint: without them a skip could not see a source edit,
     * so the check declines instead.
     */
    static BuildFingerprint.Builder incrementalInputs(String purePlatformVersion, String repositories, File outputDirectory, File sourceDirectory, URL[] classpath)
    {
        if ((classpath == null) || (classpath.length == 0) || (sourceDirectory == null) || !sourceDirectory.isDirectory())
        {
            return null;
        }
        return BuildFingerprint.builder()
                .add("generator", PureJarGenerator.class.getName())
                .add("purePlatformVersion", purePlatformVersion)
                .add("repositories", repositories)
                .add("outputDirectory", outputDirectory)
                .addFileTree("sourceDirectory", sourceDirectory)
                .addClasspathPureInputs("classpath", classpath, outputDirectory);
    }

    /**
     * The generation classpath, read from the class loader {@code exec:java} runs the generator beneath.
     * The whole parent chain is walked rather than just the first loader, so the plugin nesting its
     * loader differently does not silently empty the classpath.
     * <p>
     * Null when no loader in the chain exposes URLs. {@code java.class.path} is deliberately not used as
     * a fallback: under {@code exec:java} it holds Maven's own launcher classpath, not the project's, so
     * it would produce a fingerprint that looks valid and is blind to every dependency.
     */
    static URL[] generationClasspath(ClassLoader classLoader)
    {
        MutableList<URL> urls = Lists.mutable.empty();
        MutableSet<String> seen = Sets.mutable.empty();
        for (ClassLoader loader = classLoader; loader != null; loader = loader.getParent())
        {
            if (loader instanceof URLClassLoader)
            {
                for (URL url : ((URLClassLoader) loader).getURLs())
                {
                    if (seen.add(url.toString()))
                    {
                        urls.add(url);
                    }
                }
            }
        }
        return urls.isEmpty() ? null : urls.toArray(new URL[0]);
    }

    /**
     * Dumps the individual fingerprint records, for diagnosing why a run did not skip. Enabled with
     * {@code -Dlegend.pure.incremental.debug=true}, as in the mojos.
     */
    private static void writeFingerprintInputs(BuildFingerprint.Builder inputs, File buildDirectory, Log log)
    {
        File dump = new File(buildDirectory, "legend-pure-generate-par.fingerprint-inputs");
        try
        {
            Files.write(dump.toPath(), inputs.lines(), StandardCharsets.UTF_8);
            log.info("  Wrote fingerprint inputs to " + dump);
        }
        catch (IOException e)
        {
            log.info("  Could not write fingerprint inputs: " + e);
        }
    }

    public static void doGeneratePAR(Set<String> repositories, Set<String> excludedRepositories, Set<String> extraRepositories, String purePlatformVersion, String modelVersion, File sourceDirectory, File outputDirectory, Log log) throws Exception
    {
        doGeneratePAR(repositories, excludedRepositories, extraRepositories, purePlatformVersion, modelVersion, sourceDirectory, outputDirectory, Thread.currentThread().getContextClassLoader(), log);
    }

    public static void doGeneratePAR(Set<String> repositories, Set<String> excludedRepositories, Set<String> extraRepositories, String purePlatformVersion, String modelVersion, File sourceDirectory, File outputDirectory, ClassLoader cl, Log log) throws Exception
    {
        long start = System.nanoTime();
        try
        {
            ParserService ps = new ParserService(cl);

            log.debug("Generating Pure PAR file(s)");
            log.debug("  Requested repositories: " + repositories);
            log.debug("  Excluded repositories: " + excludedRepositories);
            log.debug("  Extra repositories: " + extraRepositories);
            CodeRepositorySet resolvedRepositories = resolveRepositories(repositories, excludedRepositories, extraRepositories, cl, log);
            log.debug("  Specified repositories (with resolved dependencies): " + resolvedRepositories.getRepositories().collect(CodeRepository::getName).makeString("[", ",", "]"));
            log.debug("  Register DSLs: " + ps.parsers().collect(Parser::getName).makeString(", "));
            log.debug("  Register in-line DSLs: " + ps.inlineDSLs().collect(InlineDSL::getName).makeString(", "));
            log.debug("  Pure platform version: " + purePlatformVersion);
            log.debug("  Model version: " + modelVersion);
            log.debug("  Pure source directory: " + sourceDirectory);
            log.debug("  Output directory: " + outputDirectory);

            log.info("  Starting compilation and generation of Pure PAR file(s)");
            PureJarSerializer.writePureRepositoryJars(outputDirectory.toPath(), (sourceDirectory == null) ? null : sourceDirectory.toPath(), purePlatformVersion, modelVersion, resolvedRepositories, cl, log);
        }
        catch (Exception e)
        {
            log.error(String.format(Locale.ROOT, "  -> Pure PAR generation failed (%.9fs)", durationSinceInSeconds(start)), e);
            throw e;
        }
        log.info(String.format(Locale.ROOT, "  -> Finished Pure PAR generation in %.9fs", durationSinceInSeconds(start)));
    }

    private static CodeRepositorySet resolveRepositories(Set<String> repositories, Set<String> excludedRepositories, Set<String> extraRepositories, ClassLoader classLoader, Log log)
    {
        RichIterable<CodeRepository> cpRepositories = CodeRepositoryProviderHelper.findCodeRepositories(classLoader, true);
        log.debug("  Found repositories (in the classpath): " + cpRepositories.collect(CodeRepository::getName).makeString("[", ",", "]"));
        CodeRepositorySet.Builder builder = CodeRepositorySet.builder().withCodeRepositories(cpRepositories);
        CodeRepositoryProviderHelper.addExtraRepositories(builder, classLoader, extraRepositories);
        if (excludedRepositories != null)
        {
            builder.withoutCodeRepositories(excludedRepositories);
        }
        if ((repositories != null) && !repositories.isEmpty())
        {
            builder.subset(repositories);
        }
        return builder.build();
    }

    private static double durationSinceInSeconds(long startNanos)
    {
        return durationInSeconds(startNanos, System.nanoTime());
    }

    private static double durationInSeconds(long startNanos, long endNanos)
    {
        return (endNanos - startNanos) / 1_000_000_000.0;
    }
}
