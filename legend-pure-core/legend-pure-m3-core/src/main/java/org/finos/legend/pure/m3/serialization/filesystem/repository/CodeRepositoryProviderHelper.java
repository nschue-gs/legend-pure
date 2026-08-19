// Copyright 2021 Goldman Sachs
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

import org.eclipse.collections.api.RichIterable;
import org.eclipse.collections.api.block.predicate.Predicate;
import org.eclipse.collections.api.factory.Lists;
import org.eclipse.collections.api.factory.Sets;
import org.eclipse.collections.api.set.MutableSet;
import org.eclipse.collections.impl.utility.Iterate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ServiceLoader;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class CodeRepositoryProviderHelper
{
    public static Predicate<String> notPlatformAndCoreString = c -> !c.startsWith("platform") && !c.startsWith("core");
    public static Predicate<CodeRepository> notPlatformAndCore = c -> notPlatformAndCoreString.accept(c.getName());
    public static Predicate<String> platformAndCoreString = c -> c.startsWith("platform") || c.startsWith("core");
    public static Predicate<CodeRepository> platformAndCore = c -> platformAndCoreString.accept(c.getName());

    public static RichIterable<CodeRepository> findCodeRepositories(Path directory)
    {
        try (Stream<Path> stream = Files.walk(directory, 1))
        {
            return stream.filter(p -> p.toString().endsWith("definition.json"))
                    .map(GenericCodeRepository::build)
                    .collect(Collectors.toCollection(Lists.mutable::empty));
        }
        catch (IOException e)
        {
            throw new UncheckedIOException(e);
        }
    }

    public static RichIterable<CodeRepository> allCodeRepositories(Path directory)
    {
        return Lists.mutable.withAll(findCodeRepositories()).withAll(findCodeRepositories(directory));
    }

    /**
     * Find platform code repository accessible via a {@linkplain CodeRepositoryProvider}.
     *
     * @return platform code repositories
     */
    public static CodeRepository findPlatformCodeRepository()
    {
        return findCodeRepositories(false).detect(c -> "platform".equals(c.getName()));
    }

    /**
     * Find all code repositories accessible via a {@linkplain CodeRepositoryProvider}.
     *
     * @return all code repositories
     */
    public static RichIterable<CodeRepository> findCodeRepositories()
    {
        return findCodeRepositories(false);
    }

    /**
     * Find all code repositories accessible via a {@linkplain CodeRepositoryProvider}. If refresh is true, then any
     * provider caches will be cleared.
     *
     * @param refresh whether to refresh caches
     * @return all code repositories
     */
    public static RichIterable<CodeRepository> findCodeRepositories(boolean refresh)
    {
        return getRepositories(ServiceLoader.load(CodeRepositoryProvider.class), refresh);
    }

    /**
     * Find all code repositories accessible via a {@linkplain CodeRepositoryProvider} in the given class loader.
     *
     * @param classLoader class loader
     * @return all code repositories
     */
    public static RichIterable<CodeRepository> findCodeRepositories(ClassLoader classLoader)
    {
        return findCodeRepositories(classLoader, false);
    }

    /**
     * Find all code repositories accessible via a {@linkplain CodeRepositoryProvider} in the given class loader. If
     * refresh is true, then any provider caches will be cleared.
     *
     * @param classLoader class loader
     * @param refresh     whether to refresh caches
     * @return all code repositories
     */
    public static RichIterable<CodeRepository> findCodeRepositories(ClassLoader classLoader, boolean refresh)
    {
        return getRepositories(ServiceLoader.load(CodeRepositoryProvider.class, classLoader), refresh);
    }

    private static RichIterable<CodeRepository> getRepositories(ServiceLoader<CodeRepositoryProvider> serviceLoader, boolean reload)
    {
        if (reload)
        {
            serviceLoader.reload();
        }
        return Iterate.flatCollect(serviceLoader, CodeRepositoryProvider::repositories, Lists.mutable.empty());
    }

    public static boolean isCoreRepository(CodeRepository codeRepository)
    {
        return codeRepository != null && codeRepository.getName() != null && codeRepository.getName().startsWith("core");
    }

    /**
     * Resolve an explicitly declared extra repository, given either as a classpath resource or as a
     * file path.
     *
     * @param classLoader     class loader to resolve a resource against
     * @param extraRepository resource name or file path of a repository definition
     * @return the repository
     */
    public static GenericCodeRepository buildExtraRepository(ClassLoader classLoader, String extraRepository)
    {
        // First check if this is a resource
        URL url = classLoader.getResource(extraRepository);
        if (url != null)
        {
            try
            {
                return GenericCodeRepository.build(url);
            }
            catch (Exception e)
            {
                throw new RuntimeException("Error loading extra repository \"" + extraRepository + "\" from resource " + url, e);
            }
        }

        // If it's not a resource, assume it is a file path
        try
        {
            return GenericCodeRepository.build(Paths.get(extraRepository));
        }
        catch (Exception e)
        {
            throw new RuntimeException("Error loading extra repository \"" + extraRepository + "\"", e);
        }
    }

    /**
     * Add explicitly declared extra repositories to a builder that has already been populated from
     * the classpath.
     * <p>
     * An explicit declaration is treated as the source of truth and replaces any same-named
     * repository already discovered on the classpath. This matters because the generation goals run
     * at {@code generate-sources}, before {@code process-resources} refreshes {@code target/classes} —
     * so a classpath hit may be a stale copy of the definition left by a previous build. It is also
     * what allows these goals to run over a populated {@code target/} at all, rather than failing
     * with "The code repository &lt;name&gt; already exists!".
     * <p>
     * Two different explicit declarations of the same name remain an error.
     *
     * @param builder           builder already populated from the classpath
     * @param classLoader       class loader to resolve resources against
     * @param extraRepositories resource names or file paths of repository definitions
     */
    public static void addExtraRepositories(CodeRepositorySet.Builder builder, ClassLoader classLoader, Iterable<String> extraRepositories)
    {
        if (extraRepositories == null)
        {
            return;
        }
        MutableSet<String> explicitRepositories = Sets.mutable.empty();
        for (String extraRepository : extraRepositories)
        {
            GenericCodeRepository extra = buildExtraRepository(classLoader, extraRepository);
            if (!explicitRepositories.add(extra.getName()))
            {
                throw new IllegalStateException("The code repository " + extra.getName() + " already exists!");
            }
            builder.removeCodeRepository(extra.getName());
            builder.addCodeRepository(extra);
        }
    }
}
