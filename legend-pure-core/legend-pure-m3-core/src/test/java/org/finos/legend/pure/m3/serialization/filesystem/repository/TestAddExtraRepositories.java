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

package org.finos.legend.pure.m3.serialization.filesystem.repository;

import org.eclipse.collections.api.factory.Lists;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Covers {@link CodeRepositoryProviderHelper#addExtraRepositories}, which is what allows the Pure
 * generation goals to run over a populated target/ directory. Before this existed, a repository that
 * was both discovered on the classpath and declared explicitly made the build fail with
 * "The code repository &lt;name&gt; already exists!".
 */
public class TestAddExtraRepositories
{
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private File definition(String name, String pattern, String... dependencies) throws IOException
    {
        StringBuilder deps = new StringBuilder();
        for (int i = 0; i < dependencies.length; i++)
        {
            deps.append(i == 0 ? "" : ",").append('"').append(dependencies[i]).append('"');
        }
        String json = "{\"name\":\"" + name + "\",\"pattern\":\"" + pattern + "\",\"dependencies\":[" + deps + "]}";
        File file = this.tmp.newFile(name + ".definition.json");
        Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static ClassLoader emptyClassLoader()
    {
        // No resources, so buildExtraRepository falls through to the file-path branch.
        return new ClassLoader(null)
        {
        };
    }

    @Test
    public void testExplicitRepositoryReplacesClasspathRepositoryOfTheSameName() throws IOException
    {
        // Same name as the classpath entry, but a distinguishable pattern so we can tell which won.
        File spec = definition("test_repo_dup", "explicit::.*");
        GenericCodeRepository fromClasspath = new GenericCodeRepository("test_repo_dup", "classpath::.*");

        CodeRepositorySet.Builder builder = CodeRepositorySet.builder().withCodeRepository(fromClasspath);
        CodeRepositoryProviderHelper.addExtraRepositories(builder, emptyClassLoader(), Lists.mutable.with(spec.getAbsolutePath()));
        CodeRepositorySet set = builder.build();

        Assert.assertEquals(1, set.size());
        CodeRepository resolved = set.getRepository("test_repo_dup");
        Assert.assertTrue("explicit declaration should win over the classpath copy", resolved.isPackageAllowed("explicit::thing"));
        Assert.assertFalse("stale classpath copy should not survive", resolved.isPackageAllowed("classpath::thing"));
    }

    @Test
    public void testExplicitRepositoryIsAddedWhenNotOnClasspath() throws IOException
    {
        File spec = definition("test_repo_new", "fresh::.*");

        CodeRepositorySet.Builder builder = CodeRepositorySet.builder();
        CodeRepositoryProviderHelper.addExtraRepositories(builder, emptyClassLoader(), Lists.mutable.with(spec.getAbsolutePath()));
        CodeRepositorySet set = builder.build();

        Assert.assertEquals(1, set.size());
        Assert.assertTrue(set.hasRepository("test_repo_new"));
    }

    @Test
    public void testTwoDifferentExplicitRepositoriesWithTheSameNameStillConflict() throws IOException
    {
        File first = definition("test_repo_clash", "one::.*");
        // Distinct directory so the two definition files can share a name on disk.
        File secondDir = this.tmp.newFolder("second");
        File second = new File(secondDir, "test_repo_clash.definition.json");
        Files.write(second.toPath(), "{\"name\":\"test_repo_clash\",\"pattern\":\"two::.*\",\"dependencies\":[]}".getBytes(StandardCharsets.UTF_8));

        CodeRepositorySet.Builder builder = CodeRepositorySet.builder();
        IllegalStateException e = Assert.assertThrows(IllegalStateException.class, () ->
                CodeRepositoryProviderHelper.addExtraRepositories(builder, emptyClassLoader(),
                        Lists.mutable.with(first.getAbsolutePath(), second.getAbsolutePath())));
        Assert.assertEquals("The code repository test_repo_clash already exists!", e.getMessage());
    }

    @Test
    public void testNullAndEmptyExtraRepositoriesAreNoOps()
    {
        GenericCodeRepository existing = new GenericCodeRepository("test_repo_keep", "keep::.*");

        CodeRepositorySet.Builder nullCase = CodeRepositorySet.builder().withCodeRepository(existing);
        CodeRepositoryProviderHelper.addExtraRepositories(nullCase, emptyClassLoader(), null);
        Assert.assertEquals(Lists.mutable.with("test_repo_keep"), nullCase.build().getRepositories().collect(CodeRepository::getName).toList());

        CodeRepositorySet.Builder emptyCase = CodeRepositorySet.builder().withCodeRepository(existing);
        CodeRepositoryProviderHelper.addExtraRepositories(emptyCase, emptyClassLoader(), Lists.mutable.empty());
        Assert.assertEquals(Lists.mutable.with("test_repo_keep"), emptyCase.build().getRepositories().collect(CodeRepository::getName).toList());
    }
}
