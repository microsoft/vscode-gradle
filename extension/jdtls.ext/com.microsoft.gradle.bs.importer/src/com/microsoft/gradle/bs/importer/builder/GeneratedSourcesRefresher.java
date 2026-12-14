package com.microsoft.gradle.bs.importer.builder;

import java.net.URI;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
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
import org.eclipse.lsp4j.TextDocumentIdentifier;

import com.microsoft.gradle.bs.importer.BuildServerConnection;
import com.microsoft.gradle.bs.importer.ImporterPlugin;
import com.microsoft.gradle.bs.importer.Utils;

import ch.epfl.scala.bsp4j.BuildTarget;
import ch.epfl.scala.bsp4j.WorkspaceBuildTargetsResult;

public final class GeneratedSourcesRefresher {

    private GeneratedSourcesRefresher() {}

    /**
     * Refreshes optional (generated / build-dir) source folders for matching Gradle BSP projects
     * and re-validates open Java buffers belonging to those projects when any folder was refreshed.
     */
    public static void refreshWorkspaceProjects(String rootProjectPath, IProgressMonitor monitor) {
        Map<URI, List<BuildTarget>> targetsByProjectUri = null;
        if (rootProjectPath != null && !rootProjectPath.isBlank()) {
            Path normalizedRoot = toNormalizedPath(rootProjectPath);
            if (normalizedRoot == null) {
                return;
            }
            targetsByProjectUri = resolveBuildTargets(normalizedRoot);
            if (targetsByProjectUri == null) {
                return;
            }
        }

        Set<IProject> matchedProjects = new LinkedHashSet<>();
        boolean anyRefreshed = false;

        for (IProject project : ProjectUtils.getAllProjects()) {
            if (!project.isAccessible() || !Utils.isGradleBuildServerProject(project)) {
                continue;
            }
            if (targetsByProjectUri != null && !belongsToBuild(project, targetsByProjectUri)) {
                continue;
            }
            matchedProjects.add(project);
            IJavaProject javaProject = ProjectUtils.getJavaProject(project);
            if (javaProject == null) {
                continue;
            }
            try {
                if (refreshOptionalSourceEntries(javaProject, monitor)) {
                    anyRefreshed = true;
                }
            } catch (CoreException e) {
                JavaLanguageServerPlugin.logException(
                    "Failed to refresh generated sources for project: " + project.getName(), e);
            }
        }

        if (anyRefreshed) {
            validateOpenBuffers(matchedProjects);
        }
    }

    /**
     * Refreshes optional {@link IClasspathEntry#CPE_SOURCE} folders of the given Java project.
     *
     * @return {@code true} if at least one folder was refreshed.
     */
    public static boolean refreshOptionalSourceEntries(IJavaProject javaProject, IProgressMonitor monitor)
            throws CoreException {
        return refreshOptionalSourceEntries(javaProject.getProject(), javaProject.getRawClasspath(), monitor);
    }

    public static boolean refreshOptionalSourceEntries(IProject project, IClasspathEntry[] rawClasspath,
            IProgressMonitor monitor) throws CoreException {
        Set<IPath> refreshedPaths = new HashSet<>();
        boolean refreshed = false;

        for (IClasspathEntry cp : rawClasspath) {
            if (cp.getEntryKind() != IClasspathEntry.CPE_SOURCE || !isOptionalSourceEntry(cp)) {
                continue;
            }
            IPath entryPath = cp.getPath();
            if (entryPath == null || entryPath.segmentCount() <= 1) {
                continue;
            }
            IPath relativePath = entryPath.removeFirstSegments(1);
            IFolder target = resolveRefreshTarget(project, relativePath);
            if (target == null) {
                continue;
            }
            IPath targetPath = target.getProjectRelativePath();
            if (isAlreadyCovered(refreshedPaths, targetPath)) {
                continue;
            }
            target.refreshLocal(IResource.DEPTH_INFINITE, monitor);
            if (targetPath != null) {
                refreshedPaths.add(targetPath);
            }
            refreshed = true;
        }
        return refreshed;
    }

    static boolean isOptionalSourceEntry(IClasspathEntry entry) {
        IClasspathAttribute[] attributes = entry.getExtraAttributes();
        if (attributes == null) {
            return false;
        }
        for (IClasspathAttribute attr : attributes) {
            if (IClasspathAttribute.OPTIONAL.equals(attr.getName()) && "true".equals(attr.getValue())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves the highest project-relative folder whose VFS existence disagrees with the filesystem
     * (for example, when {@code clean} deletes {@code build/} or a generator recreates it). When all
     * ancestors agree, refreshes the leaf folder if it exists, or returns {@code null} if absent on
     * both sides.
     */
    static IFolder resolveRefreshTarget(IProject project, IPath relativePath) {
        int segments = relativePath.segmentCount();
        for (int i = 1; i <= segments; i++) {
            IFolder candidate = project.getFolder(relativePath.uptoSegment(i));
            if (candidate == null) {
                continue;
            }
            IPath location = candidate.getLocation();
            if (location == null) {
                if (i == segments) {
                    return candidate;
                }
                continue;
            }
            boolean vfsExists = candidate.exists();
            boolean diskExists = location.toFile().exists();
            if (vfsExists != diskExists) {
                return candidate;
            }
        }

        IFolder leaf = project.getFolder(relativePath);
        if (leaf == null) {
            return null;
        }
        IPath location = leaf.getLocation();
        if (location == null || leaf.exists()) {
            return leaf;
        }
        return null;
    }

    private static boolean isAlreadyCovered(Set<IPath> refreshedPaths, IPath targetPath) {
        if (targetPath == null) {
            return false;
        }
        for (IPath existing : refreshedPaths) {
            if (existing.isPrefixOf(targetPath)) {
                return true;
            }
        }
        return false;
    }

    private static void validateOpenBuffers(Set<IProject> projects) {
        if (projects.isEmpty()) {
            return;
        }
        JavaLanguageServerPlugin plugin = JavaLanguageServerPlugin.getInstance();
        if (plugin == null || !(plugin.getProtocol() instanceof JDTLanguageServer jdtServer)) {
            return;
        }
        ICompilationUnit[] workingCopies = JavaCore.getWorkingCopies(null);
        if (workingCopies == null) {
            return;
        }
        for (ICompilationUnit wc : workingCopies) {
            IJavaProject javaProject = wc.getJavaProject();
            if (javaProject == null || !projects.contains(javaProject.getProject())) {
                continue;
            }
            String uri = JDTUtils.toURI(wc);
            if (uri != null) {
                jdtServer.validateDocument(new ValidateDocumentParams(new TextDocumentIdentifier(uri)));
            }
        }
    }

    private static Path toNormalizedPath(String pathString) {
        if (pathString == null || pathString.isBlank()) {
            return null;
        }
        try {
            return Path.of(pathString).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            JavaLanguageServerPlugin.logException("Invalid project path for generated sources refresh: " + pathString, e);
            return null;
        }
    }

    private static Map<URI, List<BuildTarget>> resolveBuildTargets(Path normalizedRoot) {
        IPath requestedPath = org.eclipse.core.runtime.Path.fromOSString(normalizedRoot.toString());
        BuildServerConnection connection = null;
        try {
            connection = ImporterPlugin.getBuildServerConnection(requestedPath);
            if (connection == null) {
                IPath workspaceRoot = ProjectUtils.findBelongedWorkspaceRoot(requestedPath);
                if (workspaceRoot != null) {
                    connection = ImporterPlugin.getBuildServerConnection(workspaceRoot);
                }
            }
        } catch (CoreException e) {
            JavaLanguageServerPlugin.logException(
                "Failed to get build server connection for project path: " + normalizedRoot, e);
            return null;
        }

        if (connection != null) {
            return fetchTargetsByProjectUri(connection);
        }

        URI requestedUri = normalizedRoot.toUri();
        for (Map.Entry<IPath, BuildServerConnection> entry : ImporterPlugin.getBuildServerConnections().entrySet()) {
            Map<URI, List<BuildTarget>> targetsByProjectUri = fetchTargetsByProjectUri(entry.getValue());
            if (targetsByProjectUri == null) {
                continue;
            }
            if (isPathUnderRoot(normalizedRoot, entry.getKey())
                    || !Utils.getBuildTargetsByProjectUri(targetsByProjectUri, requestedUri).isEmpty()) {
                return targetsByProjectUri;
            }
        }
        return null;
    }

    private static Map<URI, List<BuildTarget>> fetchTargetsByProjectUri(BuildServerConnection connection) {
        try {
            CompletableFuture<WorkspaceBuildTargetsResult> future = connection.workspaceBuildTargets();
            WorkspaceBuildTargetsResult result = future != null ? future.join() : null;
            if (result == null || result.getTargets() == null) {
                return null;
            }
            return Utils.getBuildTargetsMappedByProjectPath(result);
        } catch (Exception e) {
            JavaLanguageServerPlugin.logException(
                "Failed to fetch BSP build targets for generated sources refresh", e);
            return null;
        }
    }

    private static boolean belongsToBuild(IProject project, Map<URI, List<BuildTarget>> targetsByProjectUri) {
        URI projectUri = project.getLocationURI();
        if (projectUri == null) {
            return false;
        }
        return !Utils.getBuildTargetsByProjectUri(targetsByProjectUri, projectUri).isEmpty();
    }

    private static boolean isPathUnderRoot(Path candidate, IPath rootPath) {
        if (rootPath == null) {
            return false;
        }
        try {
            Path normalizedConnRoot = rootPath.toFile().toPath().toAbsolutePath().normalize();
            return candidate.startsWith(normalizedConnRoot);
        } catch (InvalidPathException e) {
            return false;
        }
    }
}
