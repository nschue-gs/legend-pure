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

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;

public class TestBuildFingerprint
{
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private File write(File dir, String name, String content) throws IOException
    {
        File file = new File(dir, name);
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Test
    public void testScalarInputsAffectFingerprint()
    {
        String a = BuildFingerprint.builder().add("k", "v1").compute();
        String b = BuildFingerprint.builder().add("k", "v2").compute();
        String aAgain = BuildFingerprint.builder().add("k", "v1").compute();
        Assert.assertEquals(a, aAgain);
        Assert.assertNotEquals(a, b);
        Assert.assertEquals(64, a.length());
    }

    @Test
    public void testOrderOfAdditionDoesNotMatter()
    {
        String one = BuildFingerprint.builder().add("a", "1").add("b", "2").compute();
        String two = BuildFingerprint.builder().add("b", "2").add("a", "1").compute();
        Assert.assertEquals(one, two);
    }

    @Test
    public void testEditingASourceFileChangesFingerprint() throws IOException, InterruptedException
    {
        File src = this.tmp.newFolder("src");
        write(src, "a.pure", "Class A {}");
        String before = BuildFingerprint.builder().addFileTree("src", src).compute();

        // Size differs, so this is detected regardless of filesystem timestamp granularity.
        write(src, "a.pure", "Class A { x: String[1]; }");
        String after = BuildFingerprint.builder().addFileTree("src", src).compute();
        Assert.assertNotEquals(before, after);
    }

    @Test
    public void testAddingAFileChangesFingerprint() throws IOException
    {
        File src = this.tmp.newFolder("src2");
        write(src, "a.pure", "Class A {}");
        String before = BuildFingerprint.builder().addFileTree("src", src).compute();
        write(src, "nested/b.pure", "Class B {}");
        String after = BuildFingerprint.builder().addFileTree("src", src).compute();
        Assert.assertNotEquals("a file added in a subdirectory must be seen", before, after);
    }

    @Test
    public void testAbsentTreeIsStableAndDistinctFromEmpty() throws IOException
    {
        String absent = BuildFingerprint.builder().addFileTree("src", new File(this.tmp.getRoot(), "nope")).compute();
        String absentAgain = BuildFingerprint.builder().addFileTree("src", new File(this.tmp.getRoot(), "nope")).compute();
        String empty = BuildFingerprint.builder().addFileTree("src", this.tmp.newFolder("emptydir")).compute();
        Assert.assertEquals(absent, absentAgain);
        Assert.assertNotEquals(absent, empty);
    }

    @Test
    public void testClasspathDirectoriesOnlyConsiderPureInputs() throws IOException
    {
        File dir = this.tmp.newFolder("classes");
        write(dir, "pure-core.par", "PAR-ONE");
        File generated = new File(dir, "org/finos/legend/pure/generated");
        write(generated, "Root_meta_Thing.class", "not an input");
        URL[] urls = {dir.toURI().toURL()};
        String before = BuildFingerprint.builder().addClasspathPureInputs("cp", urls).compute();

        // Generated output changing must NOT invalidate; it is output, not input.
        write(generated, "Root_meta_Thing.class", "still not an input, but longer");
        Assert.assertEquals(before, BuildFingerprint.builder().addClasspathPureInputs("cp", urls).compute());

        // A PAR changing must invalidate.
        write(dir, "pure-core.par", "PAR-TWO-IS-LONGER");
        Assert.assertNotEquals(before, BuildFingerprint.builder().addClasspathPureInputs("cp", urls).compute());
    }

    /**
     * The failure that made the first cut of this mechanism never skip: a goal's dependency classpath
     * starts with its own {@code target/classes}, which is also where it writes its PARs, so the
     * fingerprint included the goal's own output and changed on every run.
     */
    @Test
    public void testExcludedClasspathDirectoryDoesNotAffectFingerprint() throws IOException
    {
        File own = this.tmp.newFolder("ownclasses");
        File upstream = this.tmp.newFolder("upstreamclasses");
        write(own, "pure-self.par", "written by this goal");
        write(upstream, "pure-up.par", "written upstream");
        URL[] urls = {own.toURI().toURL(), upstream.toURI().toURL()};

        String before = BuildFingerprint.builder().addClasspathPureInputs("cp", urls, own).compute();

        // Rewriting our own output must not invalidate us.
        write(own, "pure-self.par", "rewritten by this goal, different length");
        Assert.assertEquals("own output must be excluded from the fingerprint",
                before, BuildFingerprint.builder().addClasspathPureInputs("cp", urls, own).compute());

        // An upstream PAR changing must still invalidate.
        write(upstream, "pure-up.par", "upstream changed, different length");
        Assert.assertNotEquals("upstream input must still be seen",
                before, BuildFingerprint.builder().addClasspathPureInputs("cp", urls, own).compute());
    }

    /**
     * The failure mode that matters for {@code build-pure-compiled-jar}: it reads its module's own
     * {@code target/classes}, where its {@code .pure} sources sit alongside the {@code .class} /
     * {@code .pmf} / {@code .pbr} files it writes. An edit to the source MUST invalidate; the goal's
     * own output must NOT. Getting this backwards would produce stale generated code rather than
     * merely failing to skip.
     */
    @Test
    public void testSourceEditInsideAnOutputDirectoryIsStillSeen() throws IOException
    {
        File classes = this.tmp.newFolder("targetclasses");
        write(classes, "core/model.pure", "Class A {}");
        write(classes, "pure-core.par", "par bytes");
        File generated = new File(classes, "org/finos/legend/pure/generated");
        write(generated, "Root_meta_Thing.class", "compiled output");
        write(new File(classes, "org/finos/legend/pure/module"), "core.pmf", "module metadata");
        URL[] urls = {classes.toURI().toURL()};

        String before = BuildFingerprint.builder().addClasspathPureInputs("cp", urls).compute();

        // The goal's own outputs churn on every run and must not invalidate it.
        write(generated, "Root_meta_Thing.class", "compiled output, regenerated and longer");
        write(new File(classes, "org/finos/legend/pure/module"), "core.pmf", "module metadata, rewritten");
        Assert.assertEquals("generated .class/.pmf output must not invalidate",
                before, BuildFingerprint.builder().addClasspathPureInputs("cp", urls).compute());

        // An edit to the module's own Pure source must invalidate.
        write(classes, "core/model.pure", "Class A { name: String[1]; }");
        Assert.assertNotEquals("an edit to a .pure source must be seen",
                before, BuildFingerprint.builder().addClasspathPureInputs("cp", urls).compute());
    }

    @Test
    public void testMarkerRoundTrip() throws IOException
    {
        File marker = new File(this.tmp.newFolder("target"), "goal.inputs");
        File output = write(this.tmp.newFolder("out"), "pure-core.par", "x");

        Assert.assertFalse("no marker yet", BuildFingerprint.isUpToDate(marker, "fp1"));
        BuildFingerprint.writeMarker(marker, "fp1", Collections.singletonList(output));
        Assert.assertTrue(BuildFingerprint.isUpToDate(marker, "fp1"));
        Assert.assertFalse("a different fingerprint is not up to date", BuildFingerprint.isUpToDate(marker, "fp2"));
    }

    @Test
    public void testMissingOutputForcesRerunEvenWhenInputsUnchanged() throws IOException
    {
        File marker = new File(this.tmp.newFolder("target2"), "goal.inputs");
        File output = write(this.tmp.newFolder("out2"), "pure-core.par", "x");
        BuildFingerprint.writeMarker(marker, "fp1", Collections.singletonList(output));
        Assert.assertTrue(BuildFingerprint.isUpToDate(marker, "fp1"));

        Assert.assertTrue(output.delete());
        Assert.assertFalse("a deleted output must force regeneration", BuildFingerprint.isUpToDate(marker, "fp1"));
    }

    @Test
    public void testFilesMatching() throws IOException
    {
        File dir = this.tmp.newFolder("outdir");
        write(dir, "pure-a.par", "a");
        write(dir, "pure-b.par", "b");
        write(dir, "notapar.txt", "c");
        Assert.assertEquals(
                Arrays.asList("pure-a.par", "pure-b.par"),
                BuildFingerprint.filesMatching(dir, ".par").stream().map(File::getName).sorted().collect(java.util.stream.Collectors.toList()));
        Assert.assertTrue(BuildFingerprint.filesMatching(new File(dir, "absent"), ".par").isEmpty());
    }
}
