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

package org.finos.legend.pure.m3.generator.par;

import org.finos.legend.pure.m3.generator.BuildFingerprint;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The up-to-date check {@link PureJarGenerator#main} applies when {@code legend.pure.incremental} is
 * set. {@code legend-pure-m3-core} generates its PAR through {@code exec:java} rather than the
 * {@code build-pure-jar} mojo -- the mojo's plugin depends on this module, so it cannot build it --
 * so the check has to live here.
 */
public class TestPureJarGeneratorIncremental
{
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testAPreviouslyGeneratedParInTheOutputDirectoryDoesNotAffectTheFingerprint() throws IOException
    {
        File sources = this.tmp.newFolder("sources");
        write(sources, "platform/a.pure", "Class A {}");
        File output = this.tmp.newFolder("target", "classes");
        URL[] classpath = urls(output);

        String beforeGenerating = fingerprint(output, sources, classpath);
        write(output, "platform.par", "the PAR this run just wrote");
        String afterGenerating = fingerprint(output, sources, classpath);

        Assert.assertEquals("the goal's own output must not be folded into its input fingerprint, or it can never match twice in a row", beforeGenerating, afterGenerating);
    }

    @Test
    public void testAPureFileAddedToAClasspathDirectoryChangesTheFingerprint() throws IOException
    {
        File sources = this.tmp.newFolder("sources");
        write(sources, "platform/a.pure", "Class A {}");
        File output = this.tmp.newFolder("target", "classes");
        File upstream = this.tmp.newFolder("upstream", "classes");
        URL[] classpath = urls(output, upstream);

        String before = fingerprint(output, sources, classpath);
        write(upstream, "other/b.pure", "Class B {}");
        String after = fingerprint(output, sources, classpath);

        Assert.assertNotEquals(before, after);
    }

    @Test
    public void testEditingAPureSourceChangesTheFingerprint() throws IOException
    {
        File sources = this.tmp.newFolder("sources");
        write(sources, "platform/a.pure", "Class A {}");
        File output = this.tmp.newFolder("target", "classes");
        URL[] classpath = urls(output);

        String before = fingerprint(output, sources, classpath);
        write(sources, "platform/a.pure", "Class A { x: String[1]; }");
        String after = fingerprint(output, sources, classpath);

        Assert.assertNotEquals(before, after);
    }

    @Test
    public void testTheRepositoryAndVersionArgumentsAffectTheFingerprint() throws IOException
    {
        File sources = this.tmp.newFolder("sources");
        write(sources, "platform/a.pure", "Class A {}");
        File output = this.tmp.newFolder("target", "classes");
        URL[] classpath = urls(output);

        String platform = PureJarGenerator.incrementalInputs("1.0.0", "platform", output, sources, classpath).compute();
        String otherRepository = PureJarGenerator.incrementalInputs("1.0.0", "other", output, sources, classpath).compute();
        String otherVersion = PureJarGenerator.incrementalInputs("2.0.0", "platform", output, sources, classpath).compute();

        Assert.assertNotEquals(platform, otherRepository);
        Assert.assertNotEquals(platform, otherVersion);
    }

    @Test
    public void testThereIsNoFingerprintWithoutASourceDirectory() throws IOException
    {
        File output = this.tmp.newFolder("target", "classes");
        File absent = new File(this.tmp.getRoot(), "no-such-directory");

        Assert.assertNull("without the module's own sources in the fingerprint a skip would miss a source edit, so the check must decline instead", PureJarGenerator.incrementalInputs("1.0.0", "platform", output, null, urls(output)));
        Assert.assertNull(PureJarGenerator.incrementalInputs("1.0.0", "platform", output, absent, urls(output)));
    }

    @Test
    public void testThereIsNoFingerprintWithoutAClasspath() throws IOException
    {
        File sources = this.tmp.newFolder("sources");
        write(sources, "platform/a.pure", "Class A {}");
        File output = this.tmp.newFolder("target", "classes");

        Assert.assertNull(PureJarGenerator.incrementalInputs("1.0.0", "platform", output, sources, null));
        Assert.assertNull(PureJarGenerator.incrementalInputs("1.0.0", "platform", output, sources, new URL[0]));
    }

    @Test
    public void testTheGenerationClasspathComesFromTheContextClassLoader() throws IOException
    {
        File entry = this.tmp.newFolder("dependency");
        try (URLClassLoader classLoader = new URLClassLoader(urls(entry), ClassLoader.getSystemClassLoader().getParent()))
        {
            URL[] found = PureJarGenerator.generationClasspath(classLoader);
            Assert.assertNotNull(found);
            Assert.assertEquals(entry.toPath().toUri().toURL(), found[0]);
        }
    }

    @Test
    public void testThereIsNoGenerationClasspathWhenNoLoaderExposesOne()
    {
        Assert.assertNull("exec:java runs in Maven's own JVM, so java.class.path is not a usable fallback -- with no URLs to read the check must decline", PureJarGenerator.generationClasspath(ClassLoader.getSystemClassLoader().getParent()));
    }

    private static String fingerprint(File output, File sources, URL[] classpath)
    {
        BuildFingerprint.Builder inputs = PureJarGenerator.incrementalInputs("1.0.0", "platform", output, sources, classpath);
        Assert.assertNotNull(inputs);
        return inputs.compute();
    }

    private static URL[] urls(File... files) throws MalformedURLException
    {
        URL[] urls = new URL[files.length];
        for (int i = 0; i < files.length; i++)
        {
            urls[i] = files[i].toPath().toUri().toURL();
        }
        return urls;
    }

    private static void write(File dir, String name, String content) throws IOException
    {
        File file = new File(dir, name);
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }
}
