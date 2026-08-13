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

package org.finos.legend.pure.maven.shared;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.Log;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Runs a Pure generator in a child JVM instead of inside the Maven process.
 *
 * <p>Pure generation builds a full CoreInstance graph, which for the largest repositories needs
 * ~3GB. Running it in-process means the Maven JVM's heap must be sized for the worst module times
 * the -T degree of parallelism, nothing is reclaimed until GC chooses to run, class metadata is
 * never unloaded, and an OOM in one module kills the whole reactor. A child process bounds the
 * heap per goal and returns everything -- heap and Metaspace -- on exit.
 */
public class ForkedGenerator
{
    private ForkedGenerator()
    {
    }

    /**
     * @param mainClass    fully-qualified class with a main method
     * @param args         arguments passed to that main method
     * @param classpath    entries forming the child JVM's classpath
     * @param heap         value for -Xmx (e.g. "3g"), or null to inherit the default
     * @param extraJvmArgs additional JVM flags, may be empty
     * @param workingDir   directory used for the temporary classpath argument file
     */
    public static void run(String mainClass, List<String> args, URL[] classpath, String heap,
                           List<String> extraJvmArgs, File workingDir, Log log) throws MojoExecutionException
    {
        Path argFile = null;
        try
        {
            argFile = writeClasspathArgFile(classpath, workingDir);

            List<String> command = new ArrayList<>();
            command.add(javaExecutable());
            if (heap != null && !heap.isEmpty())
            {
                command.add("-Xmx" + heap);
            }
            command.addAll(extraJvmArgs);
            command.add("@" + argFile.toAbsolutePath());
            command.add(mainClass);
            command.addAll(args);

            log.debug("    Forking: " + String.join(" ", command));

            Process process = new ProcessBuilder(command).inheritIO().start();
            int exitCode = process.waitFor();
            if (exitCode != 0)
            {
                throw new MojoExecutionException(mainClass + " failed in forked JVM (exit code " + exitCode + ")");
            }
        }
        catch (IOException e)
        {
            throw new MojoExecutionException("Error forking " + mainClass, e);
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new MojoExecutionException("Interrupted while running " + mainClass, e);
        }
        finally
        {
            deleteQuietly(argFile, log);
        }
    }

    /**
     * Builds the classpath for the child JVM.
     *
     * <p>In-process, the mojo wraps the project dependencies in a URLClassLoader whose <em>parent</em>
     * is the Maven plugin realm, so the plugin's own dependencies (the Pure generators and their
     * transitive libraries) resolve through normal parent-first delegation. A child JVM has no such
     * parent, so those entries must be added explicitly or the generator fails with
     * ClassNotFoundException. Plugin entries come first to preserve parent-first precedence.
     */
    public static URL[] buildChildClasspath(URL[] projectClasspath, Collection<File> pluginClasspath)
            throws MojoExecutionException
    {
        List<URL> combined = new ArrayList<>(pluginClasspath.size() + projectClasspath.length);
        for (File file : pluginClasspath)
        {
            if (file != null)
            {
                try
                {
                    combined.add(file.toURI().toURL());
                }
                catch (IOException e)
                {
                    throw new MojoExecutionException("Cannot add plugin classpath entry: " + file, e);
                }
            }
        }
        combined.addAll(Arrays.asList(projectClasspath));
        return combined.toArray(new URL[0]);
    }

    private static String javaExecutable()
    {
        return Paths.get(System.getProperty("java.home"), "bin", "java").toString();
    }

    /**
     * The classpath goes in a JDK @argfile rather than on the command line: 150+ entries routinely
     * exceeds the Windows 32KB command-line limit. Backslashes are escaped because the argfile
     * parser treats them as escape characters.
     */
    private static Path writeClasspathArgFile(URL[] classpath, File workingDir) throws IOException
    {
        String joined = Arrays.stream(classpath)
                .map(ForkedGenerator::toPathString)
                .collect(Collectors.joining(File.pathSeparator));

        Path dir = workingDir.toPath();
        Files.createDirectories(dir);
        Path argFile = Files.createTempFile(dir, "pure-fork-cp", ".txt");
        Files.write(argFile, ("-cp \"" + joined.replace("\\", "\\\\") + "\"").getBytes(StandardCharsets.UTF_8));
        return argFile;
    }

    private static String toPathString(URL url)
    {
        try
        {
            return Paths.get(url.toURI()).toString();
        }
        catch (URISyntaxException | IllegalArgumentException e)
        {
            throw new UncheckedIOException(new IOException("Cannot convert classpath entry to a path: " + url, e));
        }
    }

    private static void deleteQuietly(Path path, Log log)
    {
        if (path != null)
        {
            try
            {
                Files.deleteIfExists(path);
            }
            catch (IOException e)
            {
                log.debug("Could not delete " + path + ": " + e.getMessage());
            }
        }
    }
}
