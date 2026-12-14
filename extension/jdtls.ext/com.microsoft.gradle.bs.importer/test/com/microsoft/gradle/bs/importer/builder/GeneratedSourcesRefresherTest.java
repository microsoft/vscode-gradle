package com.microsoft.gradle.bs.importer.builder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.Path;
import org.eclipse.jdt.core.IClasspathAttribute;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.ls.core.internal.JDTUtils;
import org.eclipse.jdt.ls.core.internal.JavaLanguageServerPlugin;
import org.eclipse.jdt.ls.core.internal.ProjectUtils;
import org.eclipse.jdt.ls.core.internal.handlers.JDTLanguageServer;
import org.eclipse.jdt.ls.core.internal.lsp.ValidateDocumentParams;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import com.microsoft.gradle.bs.importer.BuildServerConnection;
import com.microsoft.gradle.bs.importer.ImporterPlugin;
import com.microsoft.gradle.bs.importer.Utils;

import ch.epfl.scala.bsp4j.BuildTarget;
import ch.epfl.scala.bsp4j.BuildTargetIdentifier;
import ch.epfl.scala.bsp4j.WorkspaceBuildTargetsResult;

public class GeneratedSourcesRefresherTest {

    @Rule
    public TemporaryFolder tempDir = new TemporaryFolder();

    private final IProgressMonitor monitor = new NullProgressMonitor();
    private MockedStatic<ProjectUtils> projectUtils;
    private MockedStatic<Utils> utils;
    private MockedStatic<ImporterPlugin> importerPlugin;
    private MockedStatic<JavaCore> javaCore;
    private MockedStatic<JavaLanguageServerPlugin> javaPlugin;
    private MockedStatic<JDTUtils> jdtUtils;

    @Before
    public void setUp() {
        projectUtils = mockStatic(ProjectUtils.class);
        utils = mockStatic(Utils.class);
        importerPlugin = mockStatic(ImporterPlugin.class);
        javaCore = mockStatic(JavaCore.class);
        javaPlugin = mockStatic(JavaLanguageServerPlugin.class);
        jdtUtils = mockStatic(JDTUtils.class);
        utils.when(() -> Utils.getBuildTargetsMappedByProjectPath(org.mockito.ArgumentMatchers.any(WorkspaceBuildTargetsResult.class)))
            .thenCallRealMethod();
        utils.when(() -> Utils.getBuildTargetsByProjectUri(org.mockito.ArgumentMatchers.anyMap(), org.mockito.ArgumentMatchers.any()))
            .thenCallRealMethod();
        utils.when(() -> Utils.getUriWithoutQuery(org.mockito.ArgumentMatchers.anyString()))
            .thenCallRealMethod();
    }

    @After
    public void tearDown() {
        jdtUtils.close();
        javaPlugin.close();
        javaCore.close();
        importerPlugin.close();
        utils.close();
        projectUtils.close();
    }

    @Test
    public void refreshesHighestDivergentAncestorWhenCleanDeletesBuildDir() throws Exception {
        File projectDir = tempDir.newFolder("demo");
        // build/ does not exist on disk (deleted by clean), but Eclipse VFS still thinks it exists.
        IProject project = mockProject("demo", projectDir);
        IFolder buildFolder = mockFolder(project, new Path("build"), new File(projectDir, "build"), true);
        IFolder generatedLeaf = mockFolder(project, new Path("build/generated/java"),
            new File(projectDir, "build/generated/java"), true);

        IJavaProject javaProject = mockJavaProject(project, optionalSource("/demo/build/generated/java"));

        assertTrue(GeneratedSourcesRefresher.refreshOptionalSourceEntries(javaProject, monitor));
        verify(buildFolder).refreshLocal(IResource.DEPTH_INFINITE, monitor);
        verify(generatedLeaf, never()).refreshLocal(IResource.DEPTH_INFINITE, monitor);
    }

    @Test
    public void registersMissingAncestorsShallowlyAndRefreshesLeafWhenGeneratorRecreatesBuildDir() throws Exception {
        File projectDir = tempDir.newFolder("demo");
        File generatedOnDisk = new File(projectDir, "build/generated/java");
        Files.createDirectories(generatedOnDisk.toPath());
        // Disk has build/generated/java, but VFS still thinks build/ does not exist.
        IProject project = mockProject("demo", projectDir);
        IFolder buildFolder = mockFolder(project, new Path("build"), new File(projectDir, "build"), false);
        IFolder generatedParent = mockFolder(project, new Path("build/generated"),
            new File(projectDir, "build/generated"), false);
        IFolder generatedLeaf = mockFolder(project, new Path("build/generated/java"), generatedOnDisk, false);

        IJavaProject javaProject = mockJavaProject(project, optionalSource("/demo/build/generated/java"));

        assertTrue(GeneratedSourcesRefresher.refreshOptionalSourceEntries(javaProject, monitor));
        verify(buildFolder).refreshLocal(IResource.DEPTH_ZERO, monitor);
        verify(generatedParent).refreshLocal(IResource.DEPTH_ZERO, monitor);
        verify(generatedLeaf).refreshLocal(IResource.DEPTH_INFINITE, monitor);
        verify(buildFolder, never()).refreshLocal(IResource.DEPTH_INFINITE, monitor);
    }

    @Test
    public void skipsOptionalResourceEntries() throws Exception {
        File projectDir = tempDir.newFolder("demo-res");
        File resourcesOnDisk = new File(projectDir, "src/main/resources");
        Files.createDirectories(resourcesOnDisk.toPath());
        IProject project = mockProject("demo-res", projectDir);
        IFolder resourcesLeaf = mockFolder(project, new Path("src/main/resources"), resourcesOnDisk, true);
        IJavaProject javaProject = mockJavaProject(project, optionalResource("/demo-res/src/main/resources"));

        projectUtils.when(ProjectUtils::getAllProjects).thenReturn(new IProject[] {project});
        utils.when(() -> Utils.isGradleBuildServerProject(project)).thenReturn(true);
        projectUtils.when(() -> ProjectUtils.getJavaProject(project)).thenReturn(javaProject);

        JavaLanguageServerPlugin plugin = mock(JavaLanguageServerPlugin.class);
        JDTLanguageServer protocol = mock(JDTLanguageServer.class);
        when(plugin.getProtocol()).thenReturn(protocol);
        javaPlugin.when(JavaLanguageServerPlugin::getInstance).thenReturn(plugin);

        assertFalse(GeneratedSourcesRefresher.refreshOptionalSourceEntries(javaProject, monitor));
        GeneratedSourcesRefresher.refreshWorkspaceProjects(null, monitor);

        verify(resourcesLeaf, never()).refreshLocal(IResource.DEPTH_INFINITE, monitor);
        verify(protocol, never()).validateDocument(org.mockito.ArgumentMatchers.any());
    }

    @Test
    public void skipsRefreshWhenMonitorIsCanceled() throws Exception {
        File projectDir = tempDir.newFolder("demo-canceled");
        IProgressMonitor canceledMonitor = new NullProgressMonitor();
        canceledMonitor.setCanceled(true);
        BuildServerConnection connection = mockConnection(buildTarget(projectDir, "demo:main"));
        importerPlugin.when(() -> ImporterPlugin.getBuildServerConnection(Path.fromOSString(projectDir.getAbsolutePath())))
            .thenReturn(connection);

        GeneratedSourcesRefresher.refreshWorkspaceProjects(projectDir.getAbsolutePath(), canceledMonitor);

        verify(connection, never()).workspaceBuildTargets();
    }

    @Test
    public void skipsNonExistentOptionalFolderWhenAbsentOnBothDiskAndVfs() throws Exception {
        File projectDir = tempDir.newFolder("demo");
        IProject project = mockProject("demo", projectDir);
        IFolder buildFolder = mockFolder(project, new Path("build"), new File(projectDir, "build"), false);
        IFolder generatedLeaf = mockFolder(project, new Path("build/generated/java"),
            new File(projectDir, "build/generated/java"), false);

        IJavaProject javaProject = mockJavaProject(project, optionalSource("/demo/build/generated/java"));

        assertFalse(GeneratedSourcesRefresher.refreshOptionalSourceEntries(javaProject, monitor));
        verify(buildFolder, never()).refreshLocal(IResource.DEPTH_INFINITE, monitor);
        verify(generatedLeaf, never()).refreshLocal(IResource.DEPTH_INFINITE, monitor);
    }

    @Test
    public void refreshesLeafAndValidatesOpenWorkingCopiesForMatchedProjects() throws Exception {
        File rootDir = tempDir.newFolder("root");
        File otherDir = tempDir.newFolder("other");
        File generatedOnDisk = new File(rootDir, "build/generated/java");
        Files.createDirectories(generatedOnDisk.toPath());

        IProject matched = mockProject("root", rootDir);
        mockFolder(matched, new Path("build"), new File(rootDir, "build"), true);
        mockFolder(matched, new Path("build/generated"), new File(rootDir, "build/generated"), true);
        IFolder leaf = mockFolder(matched, new Path("build/generated/java"), generatedOnDisk, true);
        IJavaProject matchedJava = mockJavaProject(matched, optionalSource("/root/build/generated/java"));

        IProject unrelated = mockProject("other", otherDir);
        IJavaProject unrelatedJava = mockJavaProject(unrelated, optionalSource("/other/build/generated/java"));

        projectUtils.when(ProjectUtils::getAllProjects).thenReturn(new IProject[] {matched, unrelated});
        utils.when(() -> Utils.isGradleBuildServerProject(matched)).thenReturn(true);
        utils.when(() -> Utils.isGradleBuildServerProject(unrelated)).thenReturn(true);
        projectUtils.when(() -> ProjectUtils.getJavaProject(matched)).thenReturn(matchedJava);
        projectUtils.when(() -> ProjectUtils.getJavaProject(unrelated)).thenReturn(unrelatedJava);

        ICompilationUnit openMatched = mock(ICompilationUnit.class);
        when(openMatched.getJavaProject()).thenReturn(matchedJava);
        ICompilationUnit openUnrelated = mock(ICompilationUnit.class);
        when(openUnrelated.getJavaProject()).thenReturn(unrelatedJava);
        javaCore.when(() -> JavaCore.getWorkingCopies(null))
            .thenReturn(new ICompilationUnit[] {openMatched, openUnrelated});
        jdtUtils.when(() -> JDTUtils.toURI(openMatched)).thenReturn("file:///root/App.java");
        jdtUtils.when(() -> JDTUtils.toURI(openUnrelated)).thenReturn("file:///other/Other.java");

        BuildServerConnection connection = mockConnection(buildTarget(rootDir, "root:main"));
        importerPlugin.when(() -> ImporterPlugin.getBuildServerConnection(Path.fromOSString(rootDir.getAbsolutePath())))
            .thenReturn(connection);

        JavaLanguageServerPlugin plugin = mock(JavaLanguageServerPlugin.class);
        JDTLanguageServer protocol = mock(JDTLanguageServer.class);
        when(plugin.getProtocol()).thenReturn(protocol);
        javaPlugin.when(JavaLanguageServerPlugin::getInstance).thenReturn(plugin);

        GeneratedSourcesRefresher.refreshWorkspaceProjects(rootDir.getAbsolutePath(), monitor);

        verify(leaf).refreshLocal(IResource.DEPTH_INFINITE, monitor);
        verify(unrelatedJava, never()).getRawClasspath();

        ArgumentCaptor<ValidateDocumentParams> captor = ArgumentCaptor.forClass(ValidateDocumentParams.class);
        verify(protocol).validateDocument(captor.capture());
        assertEquals("file:///root/App.java", captor.getValue().getTextDocument().getUri());
    }

    @Test
    public void refreshesSiblingDirectorySubprojectByBspMembership() throws Exception {
        File wsDir = tempDir.newFolder("ws");
        File appDir = new File(wsDir, "app");
        File libDir = new File(wsDir, "lib");
        File otherDir = tempDir.newFolder("other");
        File appGenerated = new File(appDir, "build/generated/java");
        File libGenerated = new File(libDir, "build/generated/java");
        Files.createDirectories(appGenerated.toPath());
        Files.createDirectories(libGenerated.toPath());

        IProject app = mockProject("app", appDir);
        mockFolder(app, new Path("build"), new File(appDir, "build"), true);
        mockFolder(app, new Path("build/generated"), new File(appDir, "build/generated"), true);
        IFolder appLeaf = mockFolder(app, new Path("build/generated/java"), appGenerated, true);
        IJavaProject appJava = mockJavaProject(app, optionalSource("/app/build/generated/java"));

        IProject lib = mockProject("lib", libDir);
        mockFolder(lib, new Path("build"), new File(libDir, "build"), true);
        mockFolder(lib, new Path("build/generated"), new File(libDir, "build/generated"), true);
        IFolder libLeaf = mockFolder(lib, new Path("build/generated/java"), libGenerated, true);
        IJavaProject libJava = mockJavaProject(lib, optionalSource("/lib/build/generated/java"));

        IProject unrelated = mockProject("other", otherDir);
        IJavaProject unrelatedJava = mockJavaProject(unrelated, optionalSource("/other/build/generated/java"));

        projectUtils.when(ProjectUtils::getAllProjects).thenReturn(new IProject[] {app, lib, unrelated});
        utils.when(() -> Utils.isGradleBuildServerProject(app)).thenReturn(true);
        utils.when(() -> Utils.isGradleBuildServerProject(lib)).thenReturn(true);
        utils.when(() -> Utils.isGradleBuildServerProject(unrelated)).thenReturn(true);
        projectUtils.when(() -> ProjectUtils.getJavaProject(app)).thenReturn(appJava);
        projectUtils.when(() -> ProjectUtils.getJavaProject(lib)).thenReturn(libJava);
        projectUtils.when(() -> ProjectUtils.getJavaProject(unrelated)).thenReturn(unrelatedJava);

        BuildServerConnection connection = mockConnection(
            buildTarget(appDir, "app:main"),
            buildTarget(libDir, "lib:main"));
        importerPlugin.when(() -> ImporterPlugin.getBuildServerConnection(Path.fromOSString(appDir.getAbsolutePath())))
            .thenReturn(connection);

        ICompilationUnit openApp = mock(ICompilationUnit.class);
        when(openApp.getJavaProject()).thenReturn(appJava);
        ICompilationUnit openLib = mock(ICompilationUnit.class);
        when(openLib.getJavaProject()).thenReturn(libJava);
        ICompilationUnit openOther = mock(ICompilationUnit.class);
        when(openOther.getJavaProject()).thenReturn(unrelatedJava);
        javaCore.when(() -> JavaCore.getWorkingCopies(null))
            .thenReturn(new ICompilationUnit[] {openApp, openLib, openOther});
        jdtUtils.when(() -> JDTUtils.toURI(openApp)).thenReturn("file:///ws/app/App.java");
        jdtUtils.when(() -> JDTUtils.toURI(openLib)).thenReturn("file:///ws/lib/Lib.java");
        jdtUtils.when(() -> JDTUtils.toURI(openOther)).thenReturn("file:///other/Other.java");

        JavaLanguageServerPlugin plugin = mock(JavaLanguageServerPlugin.class);
        JDTLanguageServer protocol = mock(JDTLanguageServer.class);
        when(plugin.getProtocol()).thenReturn(protocol);
        javaPlugin.when(JavaLanguageServerPlugin::getInstance).thenReturn(plugin);

        GeneratedSourcesRefresher.refreshWorkspaceProjects(appDir.getAbsolutePath(), monitor);

        verify(appLeaf).refreshLocal(IResource.DEPTH_INFINITE, monitor);
        verify(libLeaf).refreshLocal(IResource.DEPTH_INFINITE, monitor);
        verify(unrelatedJava, never()).getRawClasspath();

        ArgumentCaptor<ValidateDocumentParams> captor = ArgumentCaptor.forClass(ValidateDocumentParams.class);
        verify(protocol, times(2)).validateDocument(captor.capture());
        List<String> validatedUris = captor.getAllValues().stream()
            .map(p -> p.getTextDocument().getUri())
            .collect(Collectors.toList());
        assertEquals(List.of("file:///ws/app/App.java", "file:///ws/lib/Lib.java"), validatedUris);
    }

    @Test
    public void refreshesSiblingSubprojectBuildWhenInvokedFromSiblingPath() throws Exception {
        File wsDir = tempDir.newFolder("ws-sibling");
        File appDir = new File(wsDir, "app");
        File libDir = new File(wsDir, "lib");
        File libGenerated = new File(libDir, "build/generated/java");
        Files.createDirectories(appDir.toPath());
        Files.createDirectories(libGenerated.toPath());

        IProject app = mockProject("app", appDir);
        IJavaProject appJava = mockJavaProject(app);

        IProject lib = mockProject("lib", libDir);
        mockFolder(lib, new Path("build"), new File(libDir, "build"), true);
        mockFolder(lib, new Path("build/generated"), new File(libDir, "build/generated"), true);
        IFolder libLeaf = mockFolder(lib, new Path("build/generated/java"), libGenerated, true);
        IJavaProject libJava = mockJavaProject(lib, optionalSource("/lib/build/generated/java"));

        projectUtils.when(ProjectUtils::getAllProjects).thenReturn(new IProject[] {app, lib});
        utils.when(() -> Utils.isGradleBuildServerProject(app)).thenReturn(true);
        utils.when(() -> Utils.isGradleBuildServerProject(lib)).thenReturn(true);
        projectUtils.when(() -> ProjectUtils.getJavaProject(app)).thenReturn(appJava);
        projectUtils.when(() -> ProjectUtils.getJavaProject(lib)).thenReturn(libJava);

        BuildServerConnection connection = mockConnection(
            buildTarget(appDir, "app:main"),
            buildTarget(libDir, "lib:main"));
        importerPlugin.when(ImporterPlugin::getBuildServerConnections)
            .thenReturn(Map.of(Path.fromOSString(appDir.getAbsolutePath()), connection));

        GeneratedSourcesRefresher.refreshWorkspaceProjects(libDir.getAbsolutePath(), monitor);

        verify(libLeaf).refreshLocal(IResource.DEPTH_INFINITE, monitor);
    }

    @Test
    public void skipsRefreshWhenTaskPathDoesNotBelongToAnyBspBuild() throws Exception {
        File wsDir = tempDir.newFolder("ws-unrelated");
        File appDir = new File(wsDir, "app");
        File otherDir = tempDir.newFolder("unrelated");
        File appGenerated = new File(appDir, "build/generated/java");
        Files.createDirectories(appGenerated.toPath());

        IProject app = mockProject("app", appDir);
        IFolder appLeaf = mockFolder(app, new Path("build/generated/java"), appGenerated, true);
        IJavaProject appJava = mockJavaProject(app, optionalSource("/app/build/generated/java"));

        projectUtils.when(ProjectUtils::getAllProjects).thenReturn(new IProject[] {app});
        utils.when(() -> Utils.isGradleBuildServerProject(app)).thenReturn(true);
        projectUtils.when(() -> ProjectUtils.getJavaProject(app)).thenReturn(appJava);

        BuildServerConnection connection = mockConnection(buildTarget(appDir, "app:main"));
        importerPlugin.when(ImporterPlugin::getBuildServerConnections)
            .thenReturn(Map.of(Path.fromOSString(appDir.getAbsolutePath()), connection));

        GeneratedSourcesRefresher.refreshWorkspaceProjects(otherDir.getAbsolutePath(), monitor);

        verify(appJava, never()).getRawClasspath();
        verify(appLeaf, never()).refreshLocal(IResource.DEPTH_INFINITE, monitor);
    }

    private BuildServerConnection mockConnection(BuildTarget... targets) {
        BuildServerConnection connection = mock(BuildServerConnection.class);
        WorkspaceBuildTargetsResult result = new WorkspaceBuildTargetsResult(List.of(targets));
        when(connection.workspaceBuildTargets()).thenReturn(CompletableFuture.completedFuture(result));
        return connection;
    }

    private BuildTarget buildTarget(File projectDir, String id) {
        BuildTarget target = mock(BuildTarget.class);
        String uri = projectDir.toURI().toString();
        if (uri.endsWith("/")) {
            uri = uri.substring(0, uri.length() - 1);
        }
        when(target.getId()).thenReturn(new BuildTargetIdentifier(uri + "?id=" + id));
        return target;
    }

    private IProject mockProject(String name, File dir) {
        IProject project = mock(IProject.class);
        when(project.getName()).thenReturn(name);
        when(project.isAccessible()).thenReturn(true);
        when(project.getLocation()).thenReturn(Path.fromOSString(dir.getAbsolutePath()));
        when(project.getLocationURI()).thenReturn(dir.toURI());
        return project;
    }

    private IFolder mockFolder(IProject project, IPath relativePath, File diskFile, boolean vfsExists) {
        IFolder folder = mock(IFolder.class);
        when(folder.getProjectRelativePath()).thenReturn(relativePath);
        when(folder.getLocation()).thenReturn(Path.fromOSString(diskFile.getAbsolutePath()));
        when(folder.exists()).thenReturn(vfsExists);
        when(project.getFolder(relativePath)).thenReturn(folder);
        return folder;
    }

    private IJavaProject mockJavaProject(IProject project, IClasspathEntry... entries) throws Exception {
        IJavaProject javaProject = mock(IJavaProject.class);
        when(javaProject.getProject()).thenReturn(project);
        when(javaProject.getRawClasspath()).thenReturn(entries);
        return javaProject;
    }

    private IClasspathEntry optionalSource(String fullPath) {
        IClasspathEntry entry = mock(IClasspathEntry.class);
        when(entry.getEntryKind()).thenReturn(IClasspathEntry.CPE_SOURCE);
        when(entry.getPath()).thenReturn(new Path(fullPath));
        IClasspathAttribute optional = mock(IClasspathAttribute.class);
        when(optional.getName()).thenReturn(IClasspathAttribute.OPTIONAL);
        when(optional.getValue()).thenReturn("true");
        when(entry.getExtraAttributes()).thenReturn(new IClasspathAttribute[] {optional});
        return entry;
    }

    private IClasspathEntry optionalResource(String fullPath) {
        IClasspathEntry entry = mock(IClasspathEntry.class);
        when(entry.getEntryKind()).thenReturn(IClasspathEntry.CPE_SOURCE);
        when(entry.getPath()).thenReturn(new Path(fullPath));
        IClasspathAttribute optional = mock(IClasspathAttribute.class);
        when(optional.getName()).thenReturn(IClasspathAttribute.OPTIONAL);
        when(optional.getValue()).thenReturn("true");
        IClasspathAttribute resource = mock(IClasspathAttribute.class);
        when(resource.getName()).thenReturn("resource");
        when(resource.getValue()).thenReturn("true");
        when(entry.getExtraAttributes()).thenReturn(new IClasspathAttribute[] {optional, resource});
        return entry;
    }
}
