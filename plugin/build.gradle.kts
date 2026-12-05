/*
 * Copyright (c) KleinerHacker alias Pfeiffer C Soft 2026.
 * This work is licensed under the Apache License, Version 2.0.
 * You may not use this file except in compliance with the License.
 * You may obtain a copy of the License at:
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, this software is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations.
 */

import com.github.jk1.license.render.ReportRenderer
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.SignPluginTask

// ─────────────────────────────────────────────────────────────────────────────────────────────
// :plugin — the publishable IntelliJ plugin: the plugin implementation, `META-INF/plugin.xml`, signing,
// publishing, the `pluginVerification` matrix and the artefact level quality gates (licence report, SBOM).
// The code shared with the facets lives in the module projects, which are merged into the plugin jar as
// plugin modules below.
//
// A LEAF of the project tree, and deliberately so: the licence-report plugin reports over `project +
// subprojects`, and resolving the `runtimeClasspath` of a foreign project at execution time is rejected by
// Gradle ("Resolution of the configuration ':utils:runtimeClasspath' was attempted without an exclusive
// lock"). With no subprojects below it the report stays inside this project — and its `runtimeClasspath`
// already carries every external artefact the modules pull in, so nothing is lost.
// ─────────────────────────────────────────────────────────────────────────────────────────────

plugins {
    // The Kotlin toolchain, the bytecode level and the developer/integration test split are shared with every
    // module project and therefore come from the convention plugin in `build-logic`.
    id("mkdocs.kotlin-conventions")
    alias(libs.plugins.changelog)
    id("org.jetbrains.intellij.platform")
    id("com.github.jk1.dependency-license-report") version "3.1.4"
    id("org.cyclonedx.bom") version "3.4.1"
}

// The changelog plugin is applied in :plugin, so by default it would look for plugin/CHANGELOG.md. The one and
// only changelog lives in the repository root.
changelog {
    path = rootProject.layout.projectDirectory.file("CHANGELOG.md").asFile.absolutePath
}

intellijPlatform {
    instrumentCode = false

    pluginConfiguration {
        ideaVersion {
            sinceBuild = "263"
            untilBuild = provider { null }   // unbounded: covers 2026.3 (263) and future IDEs
        }
        // The change notes shown on the JetBrains Marketplace ("What's New") and in the IDE's plugin manager are
        // read from <change-notes> in the packaged plugin.xml - the Marketplace never reads CHANGELOG.md itself.
        // Render the CHANGELOG.md section of the version being built (CI passes the release tag as -Pversion);
        // if there is none (e.g. a -SNAPSHOT build), fall back to [Unreleased]. Resolved lazily through a
        // provider.
        //
        // Configuration cache: the lambda MUST NOT touch the `changelog` accessor (or anything else of the build
        // script) - that would capture the Project, which cannot be serialized. Instead the parsed changelog
        // (`changelog.instance`) and the version are zipped, so the lambda only works on its own parameters.
        changeNotes = changelog.instance.zip(providers.gradleProperty("version")) { log, pluginVersion ->
            val item = runCatching { log.get(pluginVersion) }.getOrNull()
                ?: log.unreleasedItem
                ?: error("CHANGELOG.md contains neither a section for $pluginVersion nor an [Unreleased] section")
            log.renderItem(
                item.withHeader(false).withEmptySections(false),
                org.jetbrains.changelog.Changelog.OutputType.HTML,
            )
        }
    }

    // Authoritative IDE matrix for `verifyPlugin` (see .claude/rules/plugin.md). The version is
    // always read from the catalog so the verified IDEs can never drift away from the platform the plugin is
    // compiled against — bumping `idea` in libs.versions.toml bumps all of them at once.
    pluginVerification {
        ides {
            create(IntelliJPlatformType.IntellijIdea, libs.versions.idea.get())
            // Rider is not distributed in a form the installer path can consume, so it is taken as an archive.
            create(IntelliJPlatformType.Rider, libs.versions.idea.get()) { useInstaller = false }
            create(IntelliJPlatformType.CLion, libs.versions.idea.get())
            create(IntelliJPlatformType.GoLand, libs.versions.idea.get())
        }
    }

    signing {
        System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let { keyStore = file(it) }
        keyStoreType = "PKCS12"
        System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() }?.let { keyStoreKeyAlias = it }

        val pwFile = System.getenv("KEYSTORE_PASSWORD_FILE")?.takeIf { it.isNotBlank() }
        keyStorePassword = if (pwFile != null) {
            providers.fileContents(layout.file(provider { File(pwFile) })).asText.map { it.trim() }
        } else {
            providers.environmentVariable("KEYSTORE_PASSWORD")
        }
    }

    publishing {
        val tokenFile = System.getenv("PUBLISH_TOKEN_FILE")?.takeIf { it.isNotBlank() }
        token = if (tokenFile != null) {
            providers.fileContents(layout.file(provider { File(tokenFile) })).asText.map { it.trim() }
        } else {
            providers.environmentVariable("PUBLISH_TOKEN")
        }
        channels = listOf(providers.gradleProperty("publishChannel").getOrElse("default"))
    }
}

dependencies {
    // Jackson is NOT taken from Maven (libs.jackson.yaml / libs.jackson.kotlin stay unused in the catalog):
    // shipping those jars makes the Plugin Verifier report dozens of unresolved references inside their
    // multi-release internals. It needs no declaration at all — the platform dependency below already brings
    // it along, the same way it brings gson.

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        // The projects carrying the code. `pluginComposedModule` puts each of them on the compile classpath
        // *and* merges its jar into the single plugin jar, classes and resources alike.
        //
        // Deliberately not `pluginModule`, which ships every project as a jar of its own under `lib/modules/`
        // named after the *Gradle* project (`mkdocs.facets.material.jar`). The V2 loader looks a content
        // module up by its own name — it reads `org.pcsoft.ij.plugin.mkdocs.material.xml` off the plugin
        // classpath — and fails with "Cannot resolve org.pcsoft.ij.plugin.mkdocs.material.xml" when the
        // descriptor sits in a jar it does not read. Merged into the plugin jar, all three module descriptors
        // lie in its root, which is exactly where the loader looks.
        pluginComposedModule(implementation(project(":utils")))
        pluginComposedModule(implementation(project(":facets:api")))
        pluginComposedModule(implementation(project(":facets:material")))

        // Single source of truth for the target IDE: a local IDE when configured (Gradle property
        // `localIdePath` or env `LOCAL_IDE_PATH`), otherwise the downloaded SDK. Pointing this at an IDE
        // whose build differs from the target version makes the platform tests hang during app boot.
        val localIdePath = (providers.gradleProperty("localIdePath").orNull
            ?: providers.environmentVariable("LOCAL_IDE_PATH").orNull)?.takeIf { it.isNotBlank() }
        if (localIdePath != null) {
            local(localIdePath)
        } else {
            intellijIdea(libs.versions.idea.get())
        }
        testFramework(TestFrameworkType.Platform)

        // Plugin dependencies for compilation — these mirror the <depends> entries in plugin.xml.
        // Deliberately NOT org.jetbrains.kotlin: see the comment in plugin.xml.
        bundledPlugin("com.intellij.modules.json")
        bundledPlugin("org.jetbrains.plugins.yaml")

        // Optional at runtime (see the <depends optional="true"> entries in plugin.xml), but needed at compile
        // time: the SCM and copyright prefilling of the creation wizard talks to these plugins directly.
        bundledPlugin("Git4Idea")
        bundledPlugin("com.intellij.copyright")

        // Optional at runtime as well: the content module of the Material facet reading the style sheets
        // behind `extra_css` is loaded only where the CSS plugin is. Needed here so its tests — the ones
        // driving completion, references and the annotator, which have to run against a registered plugin —
        // have a CSS language to parse with.
        bundledPlugin("com.intellij.css")
        // The CSS PSI lies in a content module of that plugin rather than in its jar. Mirrors the
        // `<module name="intellij.css"/>` the CSS content module of the facet declares.
        bundledModule("intellij.css")

        // Git4Idea's GitRepository/GitRepositoryManager extend the DVCS base types, which live in a platform
        // module of their own. Without it Kotlin cannot even read the supertypes of what git4idea exposes.
        // Since the platform bump to 2026.3 these modules (and vcs.impl/vcs.log below) are content modules
        // of the "Version Control" plugin rather than of IDEA CORE, so that plugin has to be named as well.
        bundledPlugin("com.intellij.platform.vcs")
        bundledModule("intellij.platform.vcs.dvcs")
        bundledModule("intellij.platform.vcs.dvcs.impl")

        // GitUserRegistry.getInstance(project).getUser(root) needs these as well: VcsMappingListener (a
        // supertype of GitUserRegistry) lives in vcs.impl, VcsUser (the type getUser returns) in vcs.shared.
        // Without them Kotlin cannot read what GitUserRegistry exposes.
        bundledModule("intellij.platform.vcs.impl")
        bundledModule("intellij.platform.vcs.log")
        bundledModule("intellij.platform.vcs.shared")

        // Nothing is declared here for Jackson on purpose. It arrives transitively with the platform
        // dependency above, exactly as gson does — both are IDE libraries the platform itself loads. Naming
        // them with `bundledLibrary(…)` compiles too, but the Gradle plugin warns against it: reaching into
        // the platform's own jars is not a supported dependency path.
    }
}

// The licence-report plugin holds on to the Project instance at execution time, which the configuration
// cache (enabled in gradle.properties) rejects outright. Opting the tasks out makes Gradle skip caching for
// builds that include them instead of failing them — `buildDocs` depends on the report via
// `copyLicenceReport`. Every task of the plugin is affected, not only the report itself: `checkLicense` and
// its preparation task serialise the `Project` as well.
listOf("generateLicenseReport", "checkLicensePreparation", "checkLicense").forEach { name ->
    tasks.named(name) {
        notCompatibleWithConfigurationCache("com.github.jk1.dependency-license-report accesses Project at execution time")
    }
}

licenseReport {
    outputDir = layout.buildDirectory.dir("licences").get().asFile.absolutePath
    configurations = arrayOf("runtimeClasspath")
    renderers = arrayOf<ReportRenderer>(
        com.github.jk1.license.render.JsonReportRenderer(),
        com.github.jk1.license.render.SimpleHtmlReportRenderer()
    )
    // `checkLicense` declares `allowedLicenseFile` as a mandatory input; without it the task fails its own
    // validation ("property 'allowedLicenseFile' doesn't have a configured value") before it even runs.
    // The file states the same policy `licensee` enforces: Apache-2.0 only.
    allowedLicensesFile = file("config/allowed-licenses.json")
}

tasks {
    register<SignPluginTask>("selfSignPlugin") {
        val signPluginTask = named<SignPluginTask>("signPlugin")
        group = "intellij platform"
        description = "Sign the plugin locally with the project's own PKCS#12 keystore (.signing/)."

        archiveFile.set(signPluginTask.flatMap { it.archiveFile })
        signedArchiveFile.set(signPluginTask.flatMap { it.signedArchiveFile })
        zipSignerExecutable.set(signPluginTask.flatMap { it.zipSignerExecutable })

        keyStore.set(rootProject.layout.projectDirectory.file(".signing/keystore.p12"))
        keyStoreType.set("PKCS12")
        keyStoreKeyAlias.set(
            providers.gradleProperty("keyAlias")
                .orElse(providers.environmentVariable("KEY_ALIAS"))
                .orElse("mkdocs")
        )
        keyStorePassword.set(
            providers.gradleProperty("keyPassword")
                .orElse(providers.environmentVariable("KEYSTORE_PASSWORD"))
        )
    }
}
