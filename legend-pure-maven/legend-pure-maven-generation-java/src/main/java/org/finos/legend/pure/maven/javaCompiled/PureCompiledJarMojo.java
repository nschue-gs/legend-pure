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

package org.finos.legend.pure.maven.javaCompiled;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.DependencyResolutionException;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectDependenciesResolver;
import org.eclipse.aether.RepositorySystemSession;
import org.finos.legend.pure.m3.generator.BuildFingerprint;
import org.finos.legend.pure.maven.shared.DependencyResolutionScope;
import org.finos.legend.pure.maven.shared.ProjectDependencyResolution;
import org.finos.legend.pure.runtime.java.compiled.generation.orchestrator.JavaCodeGeneration;
import org.finos.legend.pure.runtime.java.compiled.generation.orchestrator.Log;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Locale;
import java.util.Set;

import static org.finos.legend.pure.runtime.java.compiled.generation.orchestrator.JavaCodeGeneration.durationSinceInSeconds;

@Mojo(name = "build-pure-compiled-jar", threadSafe = true,
        requiresDependencyResolution = ResolutionScope.TEST)
public class PureCompiledJarMojo extends AbstractMojo
{
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    protected MavenProject project;

    @Parameter(readonly = true, defaultValue = "${project.build.directory}")
    private File targetDirectory;

    @Parameter(readonly = true, defaultValue = "${project.build.outputDirectory}")
    private File classesDirectory;

    @Parameter(defaultValue = "false")
    private boolean skip;

    @Parameter
    private Set<String> repositories;

    @Parameter
    private Set<String> excludedRepositories;

    @Parameter
    private Set<String> extraRepositories;

    @Parameter(defaultValue = "false")
    private boolean addExternalAPI;

    @Parameter(defaultValue = "org.finos.legend.pure.generated")
    private String externalAPIPackage;

    @Parameter(defaultValue = "true")
    private boolean generateMetadata;

    @Parameter(defaultValue = "monolithic")
    private JavaCodeGeneration.GenerationType generationType;

    @Deprecated
    @Parameter(defaultValue = "false")
    private boolean useSingleDir;

    @Parameter(defaultValue = "false")
    private boolean generateSources;

    @Parameter(defaultValue = "false")
    private boolean preventJavaCompilation;

    @Parameter(defaultValue = "true")
    private boolean generatePureTests;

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

    @Parameter(readonly = true, required = true, defaultValue = "${mojoExecution}")
    private MojoExecution mojoExecution;

    @Parameter(readonly = true, required = true, defaultValue = "${repositorySystemSession}")
    private RepositorySystemSession mavenRepoSession;

    @Parameter(readonly = true, required = true, defaultValue = "${project}")
    private MavenProject mavenProject;

    @Parameter(readonly = true, required = true, defaultValue = "${project.build.outputDirectory}")
    private File projectOutputDirectory;

    @Parameter(readonly = true, required = true, defaultValue = "${project.build.testOutputDirectory}")
    private File projectTestOutputDirectory;

    /**
     * Injected as plain values rather than read off {@code project.getBuild()} /
     * {@code mojoExecution.getPlugin()}, which return {@code maven-model} types and would add an
     * undeclared dependency that {@code dependency:analyze-only} fails the build on.
     */
    @Parameter(readonly = true, defaultValue = "${plugin.version}")
    private String pluginVersion;

    /**
     * <p>Skip regeneration when this goal's inputs are unchanged since the last successful run in this
     * {@code target/} directory. Off by default, so the goal behaves exactly as before unless opted
     * in.</p>
     *
     * <p>Unlike {@code build-pure-jar} this goal has no {@code sourceDirectory}: it runs at
     * {@code compile}, after {@code process-resources}, so the module's own Pure sources reach it
     * through {@code target/classes}. Its own output lands there too, so the fingerprint separates
     * them by suffix rather than by directory — see {@link BuildFingerprint}.</p>
     */
    @Parameter(defaultValue = "false", property = "legend.pure.incremental")
    private boolean incremental;

    @Component
    private ProjectDependenciesResolver mavenProjectDependenciesResolver;

    @Override
    public void execute() throws MojoExecutionException
    {
        long start = System.nanoTime();

        URL[] dependencyUrls;
        try
        {
            DependencyResolutionScope dependencyResolutionScope = ProjectDependencyResolution.determineDependencyResolutionScope(this.dependencyScope, this.mojoExecution);
            dependencyUrls = ProjectDependencyResolution.getDependencyURLs(
                    dependencyResolutionScope,
                    this.mavenProject,
                    this.mojoExecution,
                    this.mavenRepoSession,
                    this.projectOutputDirectory,
                    this.projectTestOutputDirectory,
                    this.mavenProjectDependenciesResolver
            );
        }
        catch (DependencyResolutionException e)
        {
            throw new MojoExecutionException("Error setting up classloader with project dependencies", e);
        }

        File marker = new File(this.targetDirectory, "legend-pure-build-pure-compiled-jar.inputs");
        String fingerprint = this.incremental ? this.fingerprint(dependencyUrls) : null;
        if (this.incremental && BuildFingerprint.isUpToDate(marker, fingerprint))
        {
            getLog().info("  Pure compiled mode jar is up to date, skipping");
            return;
        }

        Log log = buildLog();

        ClassLoader savedClassLoader = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader cl = new URLClassLoader(dependencyUrls, savedClassLoader))
        {
            Thread.currentThread().setContextClassLoader(cl);
            JavaCodeGeneration.doIt(this.repositories, this.excludedRepositories, this.extraRepositories, this.generationType, this.skip, this.addExternalAPI, this.externalAPIPackage, this.generateMetadata, this.generateSources, false, this.preventJavaCompilation, this.classesDirectory, this.targetDirectory, this.generatePureTests, log);
        }
        catch (Exception e)
        {
            log.error(String.format(Locale.ROOT, "    Error (%.9fs)", durationSinceInSeconds(start)), e);
            log.error(String.format(Locale.ROOT, "    FAILURE building Pure compiled mode jar (%.9fs)", durationSinceInSeconds(start)));
            throw new MojoExecutionException("Error building Pure compiled mode jar", e);
        }
        finally
        {
            Thread.currentThread().setContextClassLoader(savedClassLoader);
        }

        // Reached only on success -- the catch above rethrows.
        if (this.incremental)
        {
            java.util.List<File> outputs = new java.util.ArrayList<>();
            outputs.add(this.classesDirectory);
            File codegen = new File(this.targetDirectory, "generated-sources");
            if (codegen.isDirectory())
            {
                outputs.add(codegen);
            }
            BuildFingerprint.writeMarker(marker, fingerprint, outputs);
        }
    }

    private String fingerprint(URL[] dependencyUrls)
    {
        // The module's own target/classes is deliberately NOT excluded: it carries this goal's Pure
        // inputs. BuildFingerprint's suffix filter keeps this goal's own .class/.pmf/.pbr output out.
        return BuildFingerprint.builder()
                .add("goal", "build-pure-compiled-jar")
                .add("plugin", this.pluginVersion)
                .add("generationType", this.generationType)
                .add("addExternalAPI", this.addExternalAPI)
                .add("externalAPIPackage", this.externalAPIPackage)
                .add("generateMetadata", this.generateMetadata)
                .add("generateSources", this.generateSources)
                .add("preventJavaCompilation", this.preventJavaCompilation)
                .add("generatePureTests", this.generatePureTests)
                .add("classesDirectory", this.classesDirectory)
                .add("targetDirectory", this.targetDirectory)
                .add("repositories", canonical(this.repositories))
                .add("excludedRepositories", canonical(this.excludedRepositories))
                .add("extraRepositories", canonical(this.extraRepositories))
                .addClasspathPureInputs("classpath", dependencyUrls)
                .compute();
    }

    /**
     * Sets iterate in unspecified order, so render them deterministically before fingerprinting.
     */
    private static String canonical(Set<String> values)
    {
        return (values == null) ? "<null>" : new java.util.TreeSet<>(values).toString();
    }

    private Log buildLog()
    {
        return new Log()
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
            public void error(String txt, Exception e)
            {
                getLog().error(txt, e);
            }

            @Override
            public void error(String format)
            {
                getLog().error(format);
            }

            @Override
            public void warn(String s)
            {
                getLog().warn(s);
            }
        };
    }
}
