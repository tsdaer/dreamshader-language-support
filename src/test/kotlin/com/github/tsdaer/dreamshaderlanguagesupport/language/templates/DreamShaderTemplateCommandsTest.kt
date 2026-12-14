package com.github.tsdaer.dreamshaderlanguagesupport.language.templates

import com.github.tsdaer.dreamshaderlanguagesupport.language.settings.DreamShaderProjectSettings
import com.github.tsdaer.dreamshaderlanguagesupport.language.templates.DreamShaderDefaultTemplatePropertiesProvider
import com.github.tsdaer.dreamshaderlanguagesupport.language.templates.DreamShaderTemplateNames
import com.github.tsdaer.dreamshaderlanguagesupport.language.templates.DreamShaderTemplateService
import com.intellij.ide.fileTemplates.FileTemplateManager
import com.intellij.ide.fileTemplates.FileTemplateUtil
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlin.io.path.*

class DreamShaderTemplateCommandsTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        val settings = project.getService(DreamShaderProjectSettings::class.java).state
        val previous = settings.sourceDirectory
        com.intellij.openapi.util.Disposer.register(testRootDisposable) { settings.sourceDirectory = previous }
        settings.sourceDirectory = "DShader"
        myFixture.addFileToProject(
            "Builtin/Texture.dsh",
            """
            Namespace Texture {
                Function Sample2DRGB(in Texture2D InputTexture, in float2 UV, out float3 Color) {
                    Color = float3(1.0, 1.0, 1.0);
                }
            }
            """.trimIndent()
        )
        myFixture.addFileToProject(
            "Builtin/Noise.dsh",
            """
            Namespace Noise {
                Function FBM2D(in float2 UV, out float Value) {
                    Value = 0.5;
                }
            }
            """.trimIndent()
        )
    }

    fun testCreateMaterialTemplateProducesValidDsm() {
        val service = DreamShaderTemplateService(project)
        val result = service.createMaterialTemplate("Templates/NewMaterial.dsm")

        assertTrue(result.success)
        val target = requireNotNull(result.targetPath)
        assertTrue(target.isRegularFile())

        val text = target.readText()
        assertTrue(text.contains("Shader("))
        assertTrue(text.contains("Properties"))
        assertTrue(text.contains("Outputs"))
        assertTrue(text.contains("Settings"))
        assertTrue(text.contains("Graph"))
        assertNoErrors("NewMaterial.dsm", text)
    }

    fun testCreateFunctionFileTemplateProducesValidDsf() {
        val service = DreamShaderTemplateService(project)
        val result = service.createFunctionTemplate("Templates/NewFunction.dsf")

        assertTrue(result.success)
        val target = requireNotNull(result.targetPath)
        assertTrue(target.isRegularFile())

        val text = target.readText()
        assertTrue(text.contains("ShaderFunction("))
        assertFalse(text.contains("Shader(Name="))
        assertNoErrors("NewFunction.dsf", text)
    }

    fun testCreateHeaderTemplateProducesValidDsh() {
        val service = DreamShaderTemplateService(project)
        val result = service.createHeaderTemplate("Templates/NewHeader.dsh")

        assertTrue(result.success)
        val target = requireNotNull(result.targetPath)
        assertTrue(target.isRegularFile())

        val text = target.readText()
        assertTrue(text.contains("Namespace"))
        assertTrue(text.contains("Function"))
        assertFalse(text.contains("ShaderFunction("))
        assertFalse(text.contains("Shader("))
        assertNoErrors("NewHeader.dsh", text)
    }

    fun testCreateTextureSampleTemplateProducesValidDsm() {
        val service = DreamShaderTemplateService(project)
        val result = service.createTextureSampleTemplate("Templates/M_TextureSample.dsm")

        assertTrue(result.success)
        val target = requireNotNull(result.targetPath)
        assertTrue(target.isRegularFile())

        val text = target.readText()
        assertTrue(text.contains("TextureSampleParameter2D"))
        assertTrue(text.contains("AlbedoTexture(Coordinates=UV)"))
        assertTrue(text.contains("Shader("))
        assertNoErrors("M_TextureSample.dsm", text)
    }

    fun testCreateNoiseMaterialTemplateProducesValidDsm() {
        val service = DreamShaderTemplateService(project)
        val result = service.createNoiseMaterialTemplate("Templates/M_NoiseMaterial.dsm")

        assertTrue(result.success)
        val target = requireNotNull(result.targetPath)
        assertTrue(target.isRegularFile())

        val text = target.readText()
        assertTrue(text.contains("sin(dot(UV"))
        assertTrue(text.contains("Shader("))
        assertNoErrors("M_NoiseMaterial.dsm", text)
    }

    fun testCreatePackageScaffoldLayout() {
        val service = DreamShaderTemplateService(project)
        val packageName = "@typedreammoon/dream-noise-template-${System.nanoTime()}"
        val result = service.createPackageScaffold(packageName)

        assertTrue(result.success)
        val root = requireNotNull(result.targetPath)
        assertTrue(root.exists())
        assertTrue(root.isDirectory())
        assertTrue(root.resolve("dreamshader.package.json").isRegularFile())
        assertTrue(root.resolve("README.md").isRegularFile())
        assertTrue(root.resolve("LICENSE").isRegularFile())
        assertTrue(root.resolve("Library").isDirectory())
        assertTrue(root.resolve("Examples").isDirectory())
        assertTrue(root.resolve("Examples").resolve("Sample.dsm").isRegularFile())

        val metadata = root.resolve("dreamshader.package.json").readText()
        assertTrue(metadata.contains(""""name": "$packageName""""))
        assertTrue(metadata.contains(""""dreamshader""""))
        assertTrue(metadata.contains("\"entry\": \"Library/"))

        val libraryFile = firstLibraryDsh(root.resolve("Library"))
        assertTrue(libraryFile.isRegularFile())

        assertNoErrors("Sample.dsm", root.resolve("Examples").resolve("Sample.dsm").readText())
        assertNoErrors(libraryFile.name, libraryFile.readText())
    }

    fun testCreatePackageScaffoldWithFullRequestWritesMetadataAndExampleToggle() {
        val service = DreamShaderTemplateService(project)
        val packageName = "@typedreammoon/full-request-${System.nanoTime()}"
        val result = service.createPackageScaffold(
            DreamShaderPackageScaffoldRequest(
                name = packageName,
                displayName = "Full Request",
                description = "A generated package with full metadata.",
                namespaceName = "FullRequest",
                author = "Dream Author",
                repository = "https://github.com/typedreammoon/full-request",
                includeExample = false
            )
        )

        assertTrue(result.success)
        val root = requireNotNull(result.targetPath)
        assertTrue(root.resolve("dreamshader.package.json").isRegularFile())
        assertFalse(root.resolve("Examples").exists())

        val metadata = root.resolve("dreamshader.package.json").readText()
        assertTrue(metadata.contains(""""displayName": "Full Request""""))
        assertTrue(metadata.contains(""""description": "A generated package with full metadata.""""))
        assertTrue(metadata.contains(""""author": "Dream Author""""))
        assertTrue(metadata.contains(""""repository": "https://github.com/typedreammoon/full-request""""))

        val libraryFile = firstLibraryDsh(root.resolve("Library"))
        assertTrue(libraryFile.readText().contains("Namespace FullRequest"))
    }

    fun testCreateMaterial2TemplateProducesValidDss() {
        val service = DreamShaderTemplateService(project)
        val result = service.createMaterial2Template("DShader/Templates/M_NewMaterial.dss")

        assertTrue(result.success)
        val target = requireNotNull(result.targetPath)
        assertTrue(target.isRegularFile())

        val text = target.readText()
        assertTrue(text.contains("#pragma material(Domain = Surface, ShadingModel = DefaultLit)"))
        assertTrue(text.contains("export void M_NewMaterial(inout material m)"))
        assertFalse(text.contains("{FILENAME}"))
        assertFalse(text.contains("{ASSETPATH}"))
        assertFalse(text.contains("{STEM}"))
        // Upstream convention: a file under DShader/Materials/ compiles to /Game/Materials/….
        assertTrue(text, text.contains("/Game/Templates/M_NewMaterial"))
        assertNoErrors("M_NewMaterial.dss", text)
    }

    fun testCreateFunction2TemplateProducesValidDss() {
        val service = DreamShaderTemplateService(project)
        val result = service.createFunction2Template("Templates/MF_NewFunction.dss")

        assertTrue(result.success)
        val target = requireNotNull(result.targetPath)
        assertTrue(target.isRegularFile())

        val text = target.readText()
        assertTrue(text.contains("export float3 MF_NewFunction(float3 InColor, float Strength = 1.0)"))
        assertFalse(text.contains("Shader("))
        assertFalse(text.contains("{STEM}"))
        assertNoErrors("MF_NewFunction.dss", text)
    }

    fun testCreateInstanceTemplateProducesValidDsi() {
        val service = DreamShaderTemplateService(project)
        val result = service.createInstanceTemplate("Templates/MI_NewInstance.dsi", "M_Skin")

        assertTrue(result.success)
        val target = requireNotNull(result.targetPath)
        assertTrue(target.isRegularFile())

        val text = target.readText()
        assertTrue(text.contains("""#pragma instance(Parent = "M_Skin")"""))
        assertFalse(text.contains("{PARENT}"))
        assertFalse(text.contains("{FILENAME}"))
        assertNoErrors("MI_NewInstance.dsi", text)
    }

    fun testCreateInstanceTemplateRejectsBlankParent() {
        val service = DreamShaderTemplateService(project)
        val result = service.createInstanceTemplate("Templates/MI_NewInstance.dsi", "   ")

        assertTrue(result.message, !result.success)
        assertFalse(result.targetPath?.isRegularFile() == true)
    }

    fun testCreateInstanceTemplateAcceptsAssetPathParent() {
        val service = DreamShaderTemplateService(project)
        val result = service.createInstanceTemplate("Templates/MI_AssetParent.dsi", "/Game/Materials/M_Skin")

        assertTrue(result.message, result.success)
        assertTrue(result.targetPath?.readText()?.contains("""#pragma instance(Parent = "/Game/Materials/M_Skin")""") == true)
        assertNoErrors("MI_NewInstance.dsi", result.targetPath?.readText().orEmpty())
    }

    fun testUpstream2FileTemplatesRenderAndParse() {
        val directory = PsiManager.getInstance(project)
            .findDirectory(myFixture.tempDirFixture.findOrCreateDir("Templates"))
            ?: throw AssertionError("could not resolve Templates directory")
        val manager = FileTemplateManager.getInstance(project)
        val provider = DreamShaderDefaultTemplatePropertiesProvider()

        val names = mapOf(
            DreamShaderTemplateNames.MATERIAL2 to "M_NewMaterial",
            DreamShaderTemplateNames.FUNCTION2 to "MF_NewFunction",
            DreamShaderTemplateNames.INSTANCE to "MI_NewInstance"
        )
        for ((templateName, fileName) in names) {
            val template = manager.getTemplate(templateName)
            assertTrue("missing file template: $templateName", template != null)

            val props = Properties()
            props.setProperty("NAME", fileName)
            provider.fillProperties(directory, props)

            val element = FileTemplateUtil.createFromTemplate(
                requireNotNull(template),
                fileName,
                props,
                directory
            )
            val text = (element as? PsiFile)?.text ?: element.containingFile.text
            assertFalse("template still contains Velocity placeholders: $templateName", text.contains("\${"))
            val extension = templateName.substringAfterLast('.')
            assertNoErrors("$fileName.$extension", text)
        }
    }

    private fun firstLibraryDsh(libraryDir: Path): Path {
        Files.list(libraryDir).use { stream ->
            return stream
                .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".dsh") }
                .findFirst()
                .orElseThrow { AssertionError("expected at least one .dsh in Library/") }
        }
    }

    private fun assertNoErrors(fileName: String, text: String) {
        myFixture.configureByText(fileName, text)
        val errors = myFixture.doHighlighting(HighlightSeverity.ERROR)
        assertTrue(
            "Expected no errors, actual: ${errors.map { it.description }}",
            errors.isEmpty()
        )
    }
}
