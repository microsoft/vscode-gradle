package com.microsoft.gradle.bs.importer.builder;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.file.Files;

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

import com.microsoft.gradle.bs.importer.Utils;

public class GeneratedSourcesRefresherTest {

    @Rule
    public TemporaryFolder tempDir = new TemporaryFolder();

    private final IProgressMonitor monitor = new NullProgressMonitor();
    private MockedStatic<ProjectUtils> projectUtils;
    private MockedStatic<Utils> utils;
    private MockedStatic<JavaCore> javaCore;
    private MockedStatic<JavaLanguageServerPlugin> javaPlugin;
    private MockedStatic<JDTUtils> jdtUtils;

    @Before
    public void setUp() {
        projectUtils = mockStatic(ProjectUtils.class);
        utils = mockStatic(Utils.class);
        javaCore = mockStatic(JavaCore.class);
        javaPlugin = mockStatic(JavaLanguageServerPlugin.class);
        jdtUtils = mockStatic(JDTUtils.class);
    }

    @After
    public void tearDown() {
        jdtUtils.close();
        javaPlugin.close();
        javaCore.close();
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
    public void refreshesHighestDivergentAncestorWhenGeneratorRecreatesBuildDir() throws Exception {
        File projectDir = tempDir.newFolder("demo");
        File generatedOnDisk = new File(projectDir, "build/generated/java");
        Files.createDirectories(generatedOnDisk.toPath());
        // Disk has build/generated/java, but VFS still thinks build/ does not exist.
        IProject project = mockProject("demo", projectDir);
        IFolder buildFolder = mockFolder(project, new Path("build"), new File(projectDir, "build"), false);
        IFolder generatedLeaf = mockFolder(project, new Path("build/generated/java"), generatedOnDisk, false);

        IJavaProject javaProject = mockJavaProject(project, optionalSource("/demo/build/generated/java"));

        assertTrue(GeneratedSourcesRefresher.refreshOptionalSourceEntries(javaProject, monitor));
        verify(buildFolder).refreshLocal(IResource.DEPTH_INFINITE, monitor);
        verify(generatedLeaf, never()).refreshLocal(IResource.DEPTH_INFINITE, monitor);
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

        JavaLanguageServerPlugin plugin = mock(JavaLanguageServerPlugin.class);
        JDTLanguageServer protocol = mock(JDTLanguageServer.class);
        when(plugin.getProtocol()).thenReturn(protocol);
        javaPlugin.when(JavaLanguageServerPlugin::getInstance).thenReturn(plugin);

        GeneratedSourcesRefresher.refreshWorkspaceProjects(rootDir.getAbsolutePath(), monitor);

        verify(leaf).refreshLocal(IResource.DEPTH_INFINITE, monitor);
        verify(unrelatedJava, never()).getRawClasspath();

        ArgumentCaptor<ValidateDocumentParams> captor = ArgumentCaptor.forClass(ValidateDocumentParams.class);
        verify(protocol).validateDocument(captor.capture());
        org.junit.Assert.assertEquals("file:///root/App.java", captor.getValue().getTextDocument().getUri());
    }

    private IProject mockProject(String name, File dir) {
        IProject project = mock(IProject.class);
        when(project.getName()).thenReturn(name);
        when(project.isAccessible()).thenReturn(true);
        when(project.getLocation()).thenReturn(Path.fromOSString(dir.getAbsolutePath()));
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
}
