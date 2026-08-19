// Copyright 2020 Goldman Sachs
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

package org.finos.legend.pure.maven.par;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.DependencyResolutionException;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectDependenciesResolver;
import org.eclipse.aether.RepositorySystemSession;
import org.finos.legend.pure.m3.generator.BuildFingerprint;
import org.finos.legend.pure.m3.generator.Log;
import org.finos.legend.pure.m3.generator.par.PureJarGenerator;
import org.finos.legend.pure.maven.shared.DependencyResolutionScope;
import org.finos.legend.pure.maven.shared.ProjectDependencyResolution;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Set;
import java.util.TreeSet;

@Mojo(
        name = "build-pure-jar",
        threadSafe = true,
        requiresDependencyResolution = ResolutionScope.TEST
)
public class PureJarMojo extends AbstractMojo
{
    @Parameter
    private String purePlatformVersion;

    @Parameter
    private String modelVersion;

    @Parameter(readonly = true, defaultValue = "${project.build.outputDirectory}")
    private File outputDirectory;

    @Parameter
    private File sourceDirectory;

    @Parameter
    private Set<String> repositories;

    @Parameter
    private Set<String> excludedRepositories;

    @Parameter
    private Set<String> extraRepositories;

    /**
     * <p>The scope of the dependencies to resolve from the Maven module. Use names from {@link DependencyResolutionScope}.
     * If not specified, defaults to
     * <ul>
     *     <li>{@code test} if the current execution phase is a "test phase"
     *     (see {@link ProjectDependencyResolution#inTestPhase(MojoExecution)}), or</li>
     *     <li>{@code compile} otherwise.</li>
     * </ul></p>
     *
     * @see DependencyResolutionScope
     */
    @Parameter
    protected String dependencyScope;

    @Parameter(readonly = true, required = true, defaultValue = "${project.build.outputDirectory}")
    private File projectOutputDirectory;

    @Parameter(readonly = true, required = true, defaultValue = "${project.build.testOutputDirectory}")
    private File projectTestOutputDirectory;

    @Parameter(readonly = true, required = true, defaultValue = "${mojoExecution}")
    private MojoExecution mojoExecution;

    @Parameter(readonly = true, required = true, defaultValue = "${repositorySystemSession}")
    private RepositorySystemSession mavenRepoSession;

    @Parameter(readonly = true, required = true, defaultValue = "${project}")
    private MavenProject mavenProject;

    /**
     * The build directory and this plugin's version are injected as plain values rather than read off
     * {@code project.getBuild()} / {@code mojoExecution.getPlugin()}, both of which return
     * {@code maven-model} types and would add an undeclared dependency that
     * {@code dependency:analyze-only} fails the build on.
     */
    @Parameter(readonly = true, required = true, defaultValue = "${project.build.directory}")
    private File buildDirectory;

    @Parameter(readonly = true, defaultValue = "${plugin.version}")
    private String pluginVersion;

    @Parameter(defaultValue = "false", property = "pure.jar.skip")
    private boolean skip;

    /**
     * <p>Skip regeneration when this goal's inputs are unchanged since the last successful run in this
     * {@code target/} directory. Off by default, so the goal behaves exactly as before unless opted
     * in.</p>
     *
     * <p>Inputs are the goal's parameters, the module's own Pure sources under
     * {@link #sourceDirectory}, and the Pure-bearing entries on the dependency classpath. See
     * {@link BuildFingerprint} for how they are identified and what that does and does not
     * detect.</p>
     */
    @Parameter(defaultValue = "false", property = "legend.pure.incremental")
    private boolean incremental;

    @Component
    private ProjectDependenciesResolver mavenProjectDependenciesResolver;

    @Override
    public void execute() throws MojoExecutionException
    {
        if (this.skip)
        {
            getLog().info("Skipping Pure JAR generation");
            return;
        }
        ClassLoader savedClassLoader = Thread.currentThread().getContextClassLoader();
        try
        {
            DependencyResolutionScope dependencyResolutionScope = ProjectDependencyResolution.determineDependencyResolutionScope(dependencyScope, mojoExecution);
            URL[] dependencyUrls = ProjectDependencyResolution.getDependencyURLs(
                    dependencyResolutionScope,
                    mavenProject,
                    mojoExecution,
                    mavenRepoSession,
                    projectOutputDirectory,
                    projectTestOutputDirectory,
                    mavenProjectDependenciesResolver
            );
            File marker = new File(this.buildDirectory, "legend-pure-build-pure-jar.inputs");
            String fingerprint = this.incremental ? this.fingerprint(dependencyUrls) : null;
            if (this.incremental && BuildFingerprint.isUpToDate(marker, fingerprint))
            {
                getLog().info("  Pure PAR generation is up to date, skipping");
                return;
            }

            try (URLClassLoader classLoader = new URLClassLoader(dependencyUrls, Thread.currentThread().getContextClassLoader()))
            {
                Thread.currentThread().setContextClassLoader(classLoader);
                this.executeWithinClassLoader(classLoader);
            }
            catch (IOException e)
            {
                throw new MojoExecutionException("Error closing classloader", e);
            }
            finally
            {
                Thread.currentThread().setContextClassLoader(savedClassLoader);
            }

            // Reached only on success -- executeWithinClassLoader propagates its failures.
            if (this.incremental)
            {
                BuildFingerprint.writeMarker(marker, fingerprint, BuildFingerprint.filesMatching(this.outputDirectory, ".par"));
            }
        }
        catch (DependencyResolutionException e)
        {
            throw new MojoExecutionException("Error setting up classloader with project dependencies", e);
        }
    }

    private String fingerprint(URL[] dependencyUrls)
    {
        BuildFingerprint.Builder builder = BuildFingerprint.builder()
                .add("goal", "build-pure-jar")
                .add("plugin", this.pluginVersion)
                .add("purePlatformVersion", this.purePlatformVersion)
                .add("modelVersion", this.modelVersion)
                .add("repositories", canonical(this.repositories))
                .add("excludedRepositories", canonical(this.excludedRepositories))
                .add("extraRepositories", canonical(this.extraRepositories))
                .add("outputDirectory", this.outputDirectory)
                .addFileTree("sourceDirectory", this.sourceDirectory);
        // Definition files may sit outside sourceDirectory, so stamp them individually too.
        if (this.extraRepositories != null)
        {
            this.extraRepositories.forEach(r -> builder.addFileTree("extraRepository", new File(r)));
        }
        // The module's own output directories are on this classpath and are where this goal writes its
        // PARs; folding them in would make the fingerprint self-invalidating.
        builder.addClasspathPureInputs("classpath", dependencyUrls, this.projectOutputDirectory, this.projectTestOutputDirectory, this.outputDirectory);
        if (Boolean.getBoolean("legend.pure.incremental.debug"))
        {
            File dump = new File(this.buildDirectory, "legend-pure-build-pure-jar.fingerprint-inputs");
            try
            {
                java.nio.file.Files.write(dump.toPath(), builder.lines(), java.nio.charset.StandardCharsets.UTF_8);
                getLog().info("  Wrote fingerprint inputs to " + dump);
            }
            catch (IOException e)
            {
                getLog().warn("Could not write fingerprint inputs: " + e);
            }
        }
        return builder.compute();
    }

    /**
     * Sets iterate in unspecified order, so render them deterministically before fingerprinting.
     */
    private static String canonical(Set<String> values)
    {
        return (values == null) ? "<null>" : new TreeSet<>(values).toString();
    }

    private void executeWithinClassLoader(ClassLoader classLoader) throws MojoExecutionException
    {
        try
        {
            PureJarGenerator.doGeneratePAR(this.repositories,
                    this.excludedRepositories,
                    this.extraRepositories,
                    this.purePlatformVersion,
                    this.modelVersion,
                    this.sourceDirectory,
                    this.outputDirectory,
                    classLoader,
                    new Log()
                    {
                        @Override
                        public void debug(String txt)
                        {
                            getLog().debug(txt);
                        }

                        @Override
                        public void info(String txt)
                        {
                            getLog().info(txt);
                        }

                        @Override
                        public void error(String txt, Throwable e)
                        {
                            getLog().error(txt, e);
                        }
                    });
        }
        catch (Exception e)
        {
            String baseMessage = "Error serializing Pure PAR";
            String eMessage = e.getMessage();
            throw new MojoExecutionException((eMessage == null) ? baseMessage : (baseMessage + ": " + eMessage), e);
        }
    }
}
