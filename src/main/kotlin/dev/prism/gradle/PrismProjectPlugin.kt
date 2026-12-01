package dev.prism.gradle

import dev.prism.gradle.dsl.FabricConfiguration
import dev.prism.gradle.dsl.ForgeConfiguration
import dev.prism.gradle.dsl.LexForgeConfiguration
import dev.prism.gradle.dsl.Forge16Configuration
import dev.prism.gradle.dsl.LegacyForgeConfiguration
import dev.prism.gradle.dsl.LoaderConfiguration
import dev.prism.gradle.dsl.ModuleConfiguration
import dev.prism.gradle.dsl.NeoForgeConfiguration
import dev.prism.gradle.dsl.PrismExtension
import dev.prism.gradle.dsl.VersionConfiguration
import dev.prism.gradle.internal.BuildPreconditions
import dev.prism.gradle.internal.CommonConfigurator
import dev.prism.gradle.internal.DependencyConfigurator
import dev.prism.gradle.internal.KotlinConfigurator
import dev.prism.gradle.internal.LoaderConfigurator
import dev.prism.gradle.internal.MavenPublishConfigurator
import dev.prism.gradle.internal.ObfuscationConfigurator
import dev.prism.gradle.internal.PublishingConfigurator
import dev.prism.gradle.internal.PrismDoctor
import dev.prism.gradle.internal.PrismLayout
import dev.prism.gradle.internal.PrismWarnings
import dev.prism.gradle.internal.RepositorySetup
import dev.prism.gradle.internal.ShadowConfigurator
import dev.prism.gradle.internal.SharedCommonConfigurator
import dev.prism.gradle.internal.TestConfigurator
import dev.prism.gradle.internal.Validation
import net.neoforged.moddevgradle.dsl.NeoForgeExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Provider

class PrismProjectPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        require(project == project.rootProject) {
            "The dev.prism plugin must only be applied to the root project."
        }

        val extension = PrismExtension(project)
        project.extensions.add("prism", extension)

        project.afterEvaluate { rootProject ->
            configureSubprojects(rootProject, extension)
        }
    }

    private fun configureSubprojects(rootProject: Project, extension: PrismExtension) {
        if (extension.metadata.version.isEmpty()) {
            extension.metadata.version = rootProject.version.toString()
        }

        if (extension.metadata.group.isEmpty()) {
            extension.metadata.group = rootProject.group.toString()
        }

        if (extension.globalKotlinVersion != null) {
            for (versionConfig in extension.versions.values) {
                if (versionConfig.kotlinVersion == null) {
                    versionConfig.kotlinVersion = extension.globalKotlinVersion
                }
            }
        }

        Validation.validate(extension)

        val sharedProject = rootProject.findProject(":common")
        val hasSharedCommon = sharedProject != null

        if (hasSharedCommon) {
            val sharedCommonConfig = extension.sharedCommonConfig
            val minJava = extension.versions.values.minOfOrNull { it.resolvedJavaVersion } ?: 21
            val javaVersion = sharedCommonConfig.javaVersion ?: minJava
            val librariesVersion = if (sharedCommonConfig.minecraftLibrariesEnabled) {
                sharedCommonConfig.minecraftLibrariesVersion ?: extension.versions.keys.minWithOrNull(::compareMinecraftVersions)
            } else {
                null
            }
            SharedCommonConfigurator.configure(sharedProject!!, extension.metadata, extension.extraRepositories, javaVersion, sharedCommonConfig, librariesVersion, maxOf(javaVersion, minJava))
            for (action in extension.sharedCommonConfig.rawProjectActions) {
                action.execute(sharedProject)
            }

            if (extension.versions.values.any { it.kotlinVersion != null }) {
                KotlinConfigurator.apply(sharedProject, extension.versions.values.first { it.kotlinVersion != null })
            }
        }

        for ((mcVersion, versionConfig) in extension.versions) {
            if (versionConfig.loaders.isEmpty()) {
                rootProject.logger.warn("Prism: version '$mcVersion' has no loaders configured, skipping.")
                continue
            }

            if (versionConfig.parchmentMinecraftVersion != null && versionConfig.parchmentMappingsVersion == null) {
                rootProject.logger.warn("Prism: version '$mcVersion' has parchmentMinecraftVersion set but parchmentMappingsVersion is missing. Parchment will not be applied.")
            }

            PrismWarnings.reportVersionLoaderMismatches(rootProject, mcVersion, versionConfig)

            BuildPreconditions.check(rootProject, mcVersion, versionConfig, "")

            val isSingleLoader = isSingleLoaderVersion(rootProject, mcVersion, versionConfig)

            if (isSingleLoader) {
                configureSingleLoader(rootProject, mcVersion, versionConfig, extension, sharedProject, hasSharedCommon)
            } else {
                configureMultiLoader(rootProject, mcVersion, versionConfig, extension, sharedProject, hasSharedCommon)
            }
        }

        val moduleNames = extension.modules.keys.toSet()

        for ((mcVersion, versionConfig) in extension.versions) {
            if (PrismLayout.isRootVersion(rootProject, "", mcVersion)) continue
            val versionProject = rootProject.findProject(":$mcVersion") ?: continue
            val isSingleLoader = isSingleLoaderVersion(rootProject, mcVersion, versionConfig)
            if (!isSingleLoader) {
                PublishingConfigurator.createVersionAggregate(versionProject)
                MavenPublishConfigurator.createVersionAggregate(versionProject)
            }
            PublishingConfigurator.linkAggregateToChild(rootProject, versionProject)
            MavenPublishConfigurator.linkAggregateToChild(rootProject, versionProject)
        }

        if (extension.modules.isNotEmpty()) {
            RepositorySetup.configure(rootProject, extension.extraRepositories)
        }

        for ((moduleName, moduleConfig) in extension.modules) {
            configureModule(rootProject, moduleName, moduleConfig, extension)
        }

        wireModuleDependencies(rootProject, extension)

        PrismDoctor.register(rootProject, extension)
    }

    private fun configureSingleLoader(
        rootProject: Project,
        mcVersion: String,
        versionConfig: VersionConfiguration,
        extension: PrismExtension,
        sharedProject: Project?,
        hasSharedCommon: Boolean,
    ) {
        val loaderConfig = versionConfig.loaders.first()
        val loaderProject = PrismLayout.singleProject(rootProject, "", mcVersion)
            ?: throw IllegalStateException(
                "Prism: Project ':$mcVersion' not found for single-loader ${loaderConfig.loaderDisplayName}.\n" +
                "Make sure settings.gradle.kts has:\n" +
                "  version(\"$mcVersion\") {\n" +
                "      ${loaderConfig.loaderName}()\n" +
                "  }\n" +
                "And the directory exists: versions/$mcVersion/"
            )

        LoaderConfigurator.configureSingle(
            loaderProject, versionConfig, loaderConfig, extension.metadata, extension.extraRepositories,
            if (hasSharedCommon) sharedProject else null
        )

        KotlinConfigurator.apply(loaderProject, versionConfig)

        DependencyConfigurator.apply(loaderProject, versionConfig.commonDeps)
        CommonConfigurator.applyDownstreamSupportDeps(loaderProject, versionConfig)

        val isFabric = loaderConfig is FabricConfiguration
        val deps = loaderDeps(loaderConfig)
        if (!isFabric) {
            val sharedShadowDeps = extension.sharedCommonConfig.deps.takeIf { hasSharedCommon && it.shadowDeps.isNotEmpty() }
            val shadowSettings = shadowSettings(extension.metadata, deps, sharedShadowDeps)
            if (shadowSettings != null) {
                ShadowConfigurator.configure(loaderProject, shadowSettings)
            }
        }

        DependencyConfigurator.apply(loaderProject, deps, isFabric)

        if (hasSharedCommon) {
            SharedCommonConfigurator.applyDownstreamSupportDeps(loaderProject, extension.sharedCommonConfig)
            DependencyConfigurator.apply(loaderProject, extension.sharedCommonConfig.deps, isFabric, isSharedCommonDownstream = true)
            SharedCommonConfigurator.wireInto(loaderProject, sharedProject!!)
            SharedCommonConfigurator.addPerTargetSources(loaderProject, sharedProject, extension.sharedCommonConfig)
        }

        versionConfig.junitVersion?.let { TestConfigurator.apply(loaderProject, it, mcVersion) }

        PrismWarnings.reportLoaderWarnings(loaderProject, loaderConfig, extension.publishingConfig)

        if (extension.publishingConfig.isConfigured) {
            PublishingConfigurator.configure(
                loaderProject, versionConfig, loaderConfig,
                extension.metadata, extension.publishingConfig
            )
        }

        if (extension.publishingConfig.hasMaven) {
            MavenPublishConfigurator.configure(
                loaderProject, versionConfig, loaderConfig,
                extension.metadata, extension.publishingConfig.mavenRepos
            )
        }

        if (shouldObfuscate(extension, versionConfig, loaderConfig)) {
            val merged = mergeObfuscationOptions(extension.obfuscateOptions, versionConfig.obfuscateOptions, loaderConfig.obfuscateOptions)
            ObfuscationConfigurator.configure(loaderProject, loaderConfig, extension.metadata, merged, extension.publishingConfig)
        }
    }

    private fun configureMultiLoader(
        rootProject: Project,
        mcVersion: String,
        versionConfig: VersionConfiguration,
        extension: PrismExtension,
        sharedProject: Project?,
        hasSharedCommon: Boolean,
    ) {
        val commonProject = rootProject.findProject(":$mcVersion:common")
            ?: throw IllegalStateException(
                "Prism: Common project ':$mcVersion:common' not found.\n" +
                "For multi-loader, settings.gradle.kts needs:\n" +
                "  version(\"$mcVersion\") {\n" +
                "      common()\n" +
                "      fabric()\n" +
                "      neoforge()\n" +
                "  }\n" +
                "Or for single-loader, remove common() and keep only one loader."
            )

        CommonConfigurator.configure(commonProject, versionConfig, extension.metadata, extension.extraRepositories)
        KotlinConfigurator.apply(commonProject, versionConfig)
        DependencyConfigurator.apply(commonProject, versionConfig.commonDeps)
        for (action in versionConfig.rawCommonProjectActions) {
            action.execute(commonProject)
        }

        if (hasSharedCommon) {
            SharedCommonConfigurator.applyDownstreamSupportDeps(commonProject, extension.sharedCommonConfig)
            DependencyConfigurator.apply(commonProject, extension.sharedCommonConfig.deps)
            SharedCommonConfigurator.wireInto(commonProject, sharedProject!!)
            SharedCommonConfigurator.addPerTargetSources(commonProject, sharedProject, extension.sharedCommonConfig)
        }

        versionConfig.junitVersion?.let { TestConfigurator.apply(commonProject, it, mcVersion) }

        if (extension.publishingConfig.hasMaven && extension.publishingConfig.publishCommonJar) {
            MavenPublishConfigurator.configureCommon(
                commonProject, versionConfig, extension.metadata, extension.publishingConfig.mavenRepos
            )
        }

        for (loaderConfig in versionConfig.loaders) {
            val loaderProject = rootProject.findProject(":$mcVersion:${loaderConfig.loaderName}")
                ?: throw IllegalStateException(
                    "Prism: Loader project ':$mcVersion:${loaderConfig.loaderName}' not found.\n" +
                    "Add ${loaderConfig.loaderName}() to settings.gradle.kts:\n" +
                    "  version(\"$mcVersion\") {\n" +
                    "      common()\n" +
                    "      ${loaderConfig.loaderName}()\n" +
                    "  }\n" +
                    "And create: versions/$mcVersion/${loaderConfig.loaderName}/"
                )

            LoaderConfigurator.configure(
                loaderProject, commonProject, versionConfig, loaderConfig, extension.metadata, extension.extraRepositories,
                if (hasSharedCommon) sharedProject else null
            )

            KotlinConfigurator.apply(loaderProject, versionConfig)

            val isFabric = loaderConfig is FabricConfiguration
            DependencyConfigurator.apply(loaderProject, versionConfig.commonDeps, isFabric)
            CommonConfigurator.applyDownstreamSupportDeps(loaderProject, versionConfig)

            val deps = loaderDeps(loaderConfig)
            if (!isFabric) {
                val sharedShadowDeps = extension.sharedCommonConfig.deps.takeIf { hasSharedCommon && it.shadowDeps.isNotEmpty() }
                val shadowSettings = shadowSettings(extension.metadata, deps, sharedShadowDeps)
                if (shadowSettings != null) {
                    ShadowConfigurator.configure(loaderProject, shadowSettings)
                }
            }

            DependencyConfigurator.apply(loaderProject, deps, isFabric)

            if (hasSharedCommon) {
                SharedCommonConfigurator.applyDownstreamSupportDeps(loaderProject, extension.sharedCommonConfig)
                DependencyConfigurator.apply(loaderProject, extension.sharedCommonConfig.deps, isFabric, isSharedCommonDownstream = true)
            }

            PrismWarnings.reportLoaderWarnings(loaderProject, loaderConfig, extension.publishingConfig)

            if (extension.publishingConfig.isConfigured) {
                PublishingConfigurator.configure(
                    loaderProject, versionConfig, loaderConfig,
                    extension.metadata, extension.publishingConfig
                )
            }

            if (extension.publishingConfig.hasMaven) {
                MavenPublishConfigurator.configure(
                    loaderProject, versionConfig, loaderConfig,
                    extension.metadata, extension.publishingConfig.mavenRepos
                )
            }

            if (shouldObfuscate(extension, versionConfig, loaderConfig)) {
                val merged = mergeObfuscationOptions(extension.obfuscateOptions, versionConfig.obfuscateOptions, loaderConfig.obfuscateOptions)
                ObfuscationConfigurator.configure(loaderProject, loaderConfig, extension.metadata, merged, extension.publishingConfig)
            }
        }
    }

    private fun configureModule(
        rootProject: Project,
        moduleName: String,
        moduleConfig: ModuleConfiguration,
        extension: PrismExtension,
    ) {
        if (moduleConfig.metadata.version.isEmpty()) {
            moduleConfig.metadata.version = rootProject.version.toString()
        }
        if (moduleConfig.metadata.group.isEmpty()) {
            moduleConfig.metadata.group = rootProject.group.toString()
        }

        if (moduleConfig.kotlinVersion != null) {
            for (versionConfig in moduleConfig.versions.values) {
                if (versionConfig.kotlinVersion == null) {
                    versionConfig.kotlinVersion = moduleConfig.kotlinVersion
                }
            }
        }

        val moduleProject = rootProject.findProject(":$moduleName")
        if (moduleProject != null) {
            RepositorySetup.configure(moduleProject, extension.extraRepositories)
        }

        for ((mcVersion, versionConfig) in moduleConfig.versions) {
            if (versionConfig.loaders.isEmpty()) {
                rootProject.logger.warn("Prism: module '$moduleName' version '$mcVersion' has no loaders configured, skipping.")
                continue
            }

            BuildPreconditions.check(rootProject, mcVersion, versionConfig, ":$moduleName")

            val isSingleLoader = versionConfig.loaders.size == 1 && rootProject.findProject(":$moduleName:$mcVersion:common") == null

            if (isSingleLoader) {
                configureModuleSingleLoader(rootProject, moduleName, mcVersion, versionConfig, moduleConfig, extension)
            } else {
                configureModuleMultiLoader(rootProject, moduleName, mcVersion, versionConfig, moduleConfig, extension)
            }
        }

        if (moduleProject != null) {
            for ((mcVersion, versionConfig) in moduleConfig.versions) {
                val versionProject = rootProject.findProject(":$moduleName:$mcVersion") ?: continue
                val isSingleLoader = versionConfig.loaders.size == 1 &&
                    rootProject.findProject(":$moduleName:$mcVersion:common") == null
                if (!isSingleLoader) {
                    PublishingConfigurator.createVersionAggregate(versionProject)
                    MavenPublishConfigurator.createVersionAggregate(versionProject)
                }
                PublishingConfigurator.linkAggregateToChild(moduleProject, versionProject)
                MavenPublishConfigurator.linkAggregateToChild(moduleProject, versionProject)
            }
            PublishingConfigurator.linkAggregateToChild(rootProject, moduleProject)
            MavenPublishConfigurator.linkAggregateToChild(rootProject, moduleProject)
        }
    }

    private fun configureModuleSingleLoader(
        rootProject: Project,
        moduleName: String,
        mcVersion: String,
        versionConfig: VersionConfiguration,
        moduleConfig: ModuleConfiguration,
        extension: PrismExtension,
    ) {
        val loaderConfig = versionConfig.loaders.first()
        val loaderProject = rootProject.findProject(":$moduleName:$mcVersion")
            ?: throw IllegalStateException(
                "Prism: Project ':$moduleName:$mcVersion' not found for module '$moduleName'."
            )

        RepositorySetup.configure(loaderProject, extension.extraRepositories)

        LoaderConfigurator.configureSingle(
            loaderProject, versionConfig, loaderConfig, moduleConfig.metadata, extension.extraRepositories
        )

        KotlinConfigurator.apply(loaderProject, versionConfig)
        DependencyConfigurator.apply(loaderProject, versionConfig.commonDeps)
        CommonConfigurator.applyDownstreamSupportDeps(loaderProject, versionConfig)

        val isFabric = loaderConfig is FabricConfiguration
        val deps = loaderDeps(loaderConfig)
        if (!isFabric) {
            val shadowSettings = shadowSettings(moduleConfig.metadata, deps)
            if (shadowSettings != null) {
                ShadowConfigurator.configure(loaderProject, shadowSettings)
            }
        }
        DependencyConfigurator.apply(loaderProject, deps, isFabric)

        PrismWarnings.reportLoaderWarnings(loaderProject, loaderConfig, moduleConfig.publishingConfig)

        if (moduleConfig.publishingConfig.isConfigured) {
            PublishingConfigurator.configure(
                loaderProject, versionConfig, loaderConfig,
                moduleConfig.metadata, moduleConfig.publishingConfig
            )
        }

        if (moduleConfig.publishingConfig.hasMaven) {
            MavenPublishConfigurator.configure(
                loaderProject, versionConfig, loaderConfig,
                moduleConfig.metadata, moduleConfig.publishingConfig.mavenRepos
            )
        }

        if (extension.obfuscateEnabled || shouldObfuscateModule(moduleConfig, versionConfig, loaderConfig)) {
            val merged = mergeObfuscationOptions(extension.obfuscateOptions, moduleConfig.obfuscateOptions, versionConfig.obfuscateOptions, loaderConfig.obfuscateOptions)
            ObfuscationConfigurator.configure(loaderProject, loaderConfig, moduleConfig.metadata, merged)
        }
    }

    private fun configureModuleMultiLoader(
        rootProject: Project,
        moduleName: String,
        mcVersion: String,
        versionConfig: VersionConfiguration,
        moduleConfig: ModuleConfiguration,
        extension: PrismExtension,
    ) {
        val commonProject = rootProject.findProject(":$moduleName:$mcVersion:common")
            ?: throw IllegalStateException(
                "Prism: Common project ':$moduleName:$mcVersion:common' not found for module '$moduleName'."
            )

        CommonConfigurator.configure(commonProject, versionConfig, moduleConfig.metadata, extension.extraRepositories)
        KotlinConfigurator.apply(commonProject, versionConfig)
        DependencyConfigurator.apply(commonProject, versionConfig.commonDeps)
        for (action in versionConfig.rawCommonProjectActions) {
            action.execute(commonProject)
        }

        if (moduleConfig.publishingConfig.hasMaven && moduleConfig.publishingConfig.publishCommonJar) {
            MavenPublishConfigurator.configureCommon(
                commonProject, versionConfig, moduleConfig.metadata, moduleConfig.publishingConfig.mavenRepos
            )
        }

        for (loaderConfig in versionConfig.loaders) {
            val loaderProject = rootProject.findProject(":$moduleName:$mcVersion:${loaderConfig.loaderName}")
                ?: throw IllegalStateException(
                    "Prism: Loader project ':$moduleName:$mcVersion:${loaderConfig.loaderName}' not found for module '$moduleName'."
                )

            LoaderConfigurator.configure(
                loaderProject, commonProject, versionConfig, loaderConfig, moduleConfig.metadata, extension.extraRepositories
            )

            KotlinConfigurator.apply(loaderProject, versionConfig)

            val isFabric = loaderConfig is FabricConfiguration
            DependencyConfigurator.apply(loaderProject, versionConfig.commonDeps, isFabric)
            CommonConfigurator.applyDownstreamSupportDeps(loaderProject, versionConfig)
            val deps = loaderDeps(loaderConfig)
            if (!isFabric) {
                val shadowSettings = shadowSettings(moduleConfig.metadata, deps)
                if (shadowSettings != null) {
                    ShadowConfigurator.configure(loaderProject, shadowSettings)
                }
            }
            DependencyConfigurator.apply(loaderProject, deps, isFabric)

            PrismWarnings.reportLoaderWarnings(loaderProject, loaderConfig, moduleConfig.publishingConfig)

            if (moduleConfig.publishingConfig.isConfigured) {
                PublishingConfigurator.configure(
                    loaderProject, versionConfig, loaderConfig,
                    moduleConfig.metadata, moduleConfig.publishingConfig
                )
            }

            if (moduleConfig.publishingConfig.hasMaven) {
                MavenPublishConfigurator.configure(
                    loaderProject, versionConfig, loaderConfig,
                    moduleConfig.metadata, moduleConfig.publishingConfig.mavenRepos
                )
            }

            if (extension.obfuscateEnabled || shouldObfuscateModule(moduleConfig, versionConfig, loaderConfig)) {
                val merged = mergeObfuscationOptions(extension.obfuscateOptions, moduleConfig.obfuscateOptions, versionConfig.obfuscateOptions, loaderConfig.obfuscateOptions)
                ObfuscationConfigurator.configure(loaderProject, loaderConfig, moduleConfig.metadata, merged)
            }
        }
    }

    private fun wireModuleDependencies(rootProject: Project, extension: PrismExtension) {
        for ((moduleName, moduleConfig) in extension.modules) {
            if (moduleConfig.moduleDependencies.isEmpty()) continue

            for (depModuleName in moduleConfig.moduleDependencies) {
                val depModuleConfig = extension.modules[depModuleName]
                    ?: throw IllegalStateException(
                        "Prism: Module '$moduleName' depends on '$depModuleName', but no module '$depModuleName' is configured."
                    )

                for ((mcVersion, versionConfig) in moduleConfig.versions) {
                    if (!depModuleConfig.versions.containsKey(mcVersion)) continue

                    val depCommon = rootProject.findProject(":$depModuleName:$mcVersion:common")
                        ?: rootProject.findProject(":$depModuleName:$mcVersion")
                        ?: continue

                    val depOutput = depCommon.tasks.named("jar").map { it.outputs.files }

                    val isSingleLoader = versionConfig.loaders.size == 1
                            && rootProject.findProject(":$moduleName:$mcVersion:common") == null

                    if (isSingleLoader) {
                        val loaderProject = rootProject.findProject(":$moduleName:$mcVersion") ?: continue
                        loaderProject.dependencies.add("compileOnly", loaderProject.files(depOutput))
                        wireDevRuntimeMod(rootProject, loaderProject, depModuleName, depModuleConfig, mcVersion, versionConfig.loaders.first().loaderName, depOutput)
                    } else {
                        val commonProject = rootProject.findProject(":$moduleName:$mcVersion:common")
                        if (commonProject != null) {
                            commonProject.dependencies.add("compileOnly", commonProject.files(depOutput))
                        }

                        for (loaderConfig in versionConfig.loaders) {
                            val loaderProject = rootProject.findProject(":$moduleName:$mcVersion:${loaderConfig.loaderName}") ?: continue
                            loaderProject.dependencies.add("compileOnly", loaderProject.files(depOutput))
                            wireDevRuntimeMod(rootProject, loaderProject, depModuleName, depModuleConfig, mcVersion, loaderConfig.loaderName, depOutput)
                        }
                    }
                }
            }
        }
    }

    private fun wireDevRuntimeMod(
        rootProject: Project,
        loaderProject: Project,
        depModuleName: String,
        depModuleConfig: ModuleConfiguration,
        mcVersion: String,
        loaderName: String,
        depOutput: Provider<FileCollection>,
    ) {
        val depLoaderProject = rootProject.findProject(":$depModuleName:$mcVersion:$loaderName")
            ?: rootProject.findProject(":$depModuleName:$mcVersion")
                ?.takeIf { rootProject.findProject(":$depModuleName:$mcVersion:common") == null }
        val neoForge = loaderProject.extensions.findByType(NeoForgeExtension::class.java)
        if (depLoaderProject != null && loaderProject.extensions.findByName("loom") != null) {
            loaderProject.dependencies.add("runtimeOnly", loaderProject.files(depLoaderProject.tasks.named("jar").map { it.outputs.files }))
            return
        }
        if (depLoaderProject == null || neoForge == null) {
            loaderProject.dependencies.add("runtimeOnly", loaderProject.files(depOutput))
            return
        }
        val depMain = depLoaderProject.extensions.getByType(JavaPluginExtension::class.java).sourceSets.getByName("main")
        loaderProject.dependencies.add("runtimeOnly", loaderProject.files(depMain.output))
        neoForge.mods.maybeCreate(depModuleConfig.metadata.modId).sourceSet(depMain)
    }

    private fun isSingleLoaderVersion(rootProject: Project, mcVersion: String, versionConfig: VersionConfiguration): Boolean =
        PrismLayout.isRootVersion(rootProject, "", mcVersion) ||
            (versionConfig.loaders.size == 1 && rootProject.findProject(":$mcVersion:common") == null)

    private fun shouldObfuscate(
        extension: PrismExtension,
        versionConfig: VersionConfiguration,
        loaderConfig: LoaderConfiguration,
    ): Boolean = extension.obfuscateEnabled || versionConfig.obfuscateEnabled || loaderConfig.obfuscateEnabled

    private fun shouldObfuscateModule(
        moduleConfig: ModuleConfiguration,
        versionConfig: VersionConfiguration,
        loaderConfig: LoaderConfiguration,
    ): Boolean = moduleConfig.obfuscateEnabled || versionConfig.obfuscateEnabled || loaderConfig.obfuscateEnabled

    private fun mergeObfuscationOptions(
        vararg sources: dev.prism.gradle.dsl.ObfuscationOptions,
    ): dev.prism.gradle.dsl.ObfuscationOptions {
        val merged = dev.prism.gradle.dsl.ObfuscationOptions()
        for (src in sources) {
            merged.keepPatterns.addAll(src.keepPatterns)
            merged.keepClassPatterns.addAll(src.keepClassPatterns)
            merged.rawRules.addAll(src.rawRules)
        }
        val last = sources.lastOrNull()
        if (last != null) {
            merged.keepLineNumbers = last.keepLineNumbers
            merged.keepSourceFile = last.keepSourceFile
            merged.optimizationPasses = last.optimizationPasses
            merged.allowAccessModification = last.allowAccessModification
            merged.repackage = last.repackage
        }
        return merged
    }

    private fun compareMinecraftVersions(a: String, b: String): Int {
        val left = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val right = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(left.size, right.size)) {
            val compared = left.getOrElse(i) { 0 }.compareTo(right.getOrElse(i) { 0 })
            if (compared != 0) return compared
        }
        return 0
    }

    private fun loaderDeps(loaderConfig: LoaderConfiguration) = when (loaderConfig) {
        is FabricConfiguration -> loaderConfig.deps
        is ForgeConfiguration -> loaderConfig.deps
        is LexForgeConfiguration -> loaderConfig.deps
        is Forge16Configuration -> loaderConfig.deps
        is NeoForgeConfiguration -> loaderConfig.deps
        is LegacyForgeConfiguration -> loaderConfig.deps
        else -> throw IllegalStateException("Unsupported loader configuration type: ${loaderConfig::class.qualifiedName}")
    }

    private fun shadowSettings(
        metadata: dev.prism.gradle.dsl.MetadataExtension,
        primary: dev.prism.gradle.dsl.DependencyBlock,
        secondary: dev.prism.gradle.dsl.DependencyBlock? = null,
    ): dev.prism.gradle.dsl.DependencyBlock.ShadowSettings? {
        val blocks = listOfNotNull(primary, secondary)
            .filter { it.shadowDeps.isNotEmpty() }
        if (blocks.isEmpty()) return null

        val prefixes = blocks.mapNotNull { it.shadowConfig.defaultRelocationPrefix }.distinct()
        require(prefixes.size <= 1) {
            "Prism: Conflicting shadow relocation prefixes declared for ${metadata.modId}: $prefixes"
        }

        val group = metadata.group.ifEmpty { "shadowed" }
        val defaultPrefix = "$group.${metadata.modId}.shadow"
        return dev.prism.gradle.dsl.DependencyBlock.ShadowSettings(
            enabled = blocks.all { it.shadowConfig.defaultRelocationEnabled },
            prefix = prefixes.singleOrNull() ?: defaultPrefix,
            includes = blocks.flatMap { it.shadowConfig.defaultRelocationIncludes }.distinct(),
            excludes = blocks.flatMap { it.shadowConfig.defaultRelocationExcludes }.distinct(),
            relocations = blocks.flatMap { it.shadowConfig.relocations },
            taskExcludes = blocks.flatMap { it.shadowConfig.taskExcludes }.distinct(),
            stripPatterns = blocks.flatMap { it.shadowConfig.stripPatterns }.distinct(),
            manifestAttributesToRemove = blocks.flatMap { it.shadowConfig.manifestAttributesToRemove }.distinct(),
            mergeServiceFileRoots = blocks.flatMap { it.shadowConfig.mergeServiceFileRoots },
            rawActions = blocks.flatMap { it.shadowConfig.rawActions },
        )
    }
}
