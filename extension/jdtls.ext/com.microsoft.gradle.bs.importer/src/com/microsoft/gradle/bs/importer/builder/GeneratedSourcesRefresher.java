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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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

    private static final long BSP_TARGETS_TIMEOUT_SECONDS = 10;

    private GeneratedSourcesRefresher() {}

    /**
     * Refreshes optional (generated / build-dir) source folders for matching Gradle BSP projects
     * and re-validates open Java buffers belonging to those projects when any folder was refreshed.
     */
    public static void refreshWorkspaceProjects(String rootProjectPath, IProgressMonitor monitor) {
        if (isCanceled(monitor)) {
            return;
        }
        Map<URI, List<BuildTarget>> targetsByProjectUri = null;
        if (rootProjectPath != null && !rootProjectPath.isBlank()) {
            Path normalizedRoot = toNormalizedPath(rootProjectPath);
            if (normalizedRoot == null) {
                return;
            }
            targetsByProjectUri = resolveBuildTargets(normalizedRoot, monitor);
            if (targetsByProjectUri == null) {
                return;
            }
        }

        Set<IProject> matchedProjects = new LinkedHashSet<>();
        boolean anyRefreshed = false;

        for (IProject project : ProjectUtils.getAllProjects()) {
            if (isCanceled(monitor)) {
                return;
            }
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

        if (anyRefreshed && !isCanceled(monitor)) {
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
            if (isCanceled(monitor)) {
                break;
            }
            if (cp.getEntryKind() != IClasspathEntry.CPE_SOURCE || !isOptionalSourceEntry(cp)) {
                continue;
            }
            IPath entryPath = cp.getPath();
            if (entryPath == null || entryPath.segmentCount() <= 1) {
                continue;
            }
            IPath relativePath = entryPath.removeFirstSegments(1);
            if (refreshEntryFolder(project, relativePath, refreshedPaths, monitor)) {
                refreshed = true;
            }
        }
        return refreshed;
    }

    static boolean isOptionalSourceEntry(IClasspathEntry entry) {
        IClasspathAttribute[] attributes = entry.getExtraAttributes();
        if (attributes == null) {
            return false;
        }
        boolean optional = false;
        for (IClasspathAttribute attr : attributes) {
            if (IClasspathAttribute.OPTIONAL.equals(attr.getName()) && "true".equals(attr.getValue())) {
                optional = true;
            } else if ("resource".equals(attr.getName()) && "true".equals(attr.getValue())) {
                return false;
            }
        }
        return optional;
    }

    /**
     * Syncs an optional generated-source folder with disk:
     * <ul>
     * <li>If an ancestor exists in VFS but was deleted on disk (e.g., {@code clean}), refreshes that
     *     highest divergent ancestor with {@link IResource#DEPTH_INFINITE} to prune stale VFS state.</li>
     * <li>If the leaf exists on disk (or has no local path), registers any missing ancestor folders
     *     with {@link IResource#DEPTH_ZERO} (avoiding indexing unrelated {@code build/} subdirectories)
     *     and refreshes the leaf with {@link IResource#DEPTH_INFINITE}.</li>
     * </ul>
     */
    private static boolean refreshEntryFolder(IProject project, IPath relativePath, Set<IPath> refreshedPaths,
            IProgressMonitor monitor) throws CoreException {
        int segments = relativePath.segmentCount();
        for (int i = 1; i <= segments; i++) {
            IFolder candidate = project.getFolder(relativePath.uptoSegment(i));
            if (candidate == null) {
                continue;
            }
            IPath location = candidate.getLocation();
            if (location != null && candidate.exists() && !location.toFile().exists()) {
                IPath candidatePath = candidate.getProjectRelativePath();
                if (isAlreadyCovered(refreshedPaths, candidatePath)) {
                    return false;
                }
                candidate.refreshLocal(IResource.DEPTH_INFINITE, monitor);
                if (candidatePath != null) {
                    refreshedPaths.add(candidatePath);
                }
                return true;
            }
        }

        IFolder leaf = project.getFolder(relativePath);
        if (leaf == null) {
            return false;
        }
        IPath leafPath = leaf.getProjectRelativePath();
        if (isAlreadyCovered(refreshedPaths, leafPath)) {
            return false;
        }
        IPath leafLocation = leaf.getLocation();
        if (leafLocation != null && !leaf.exists() && !leafLocation.toFile().exists()) {
            return false;
        }

        for (int i = 1; i < segments; i++) {
            IFolder ancestor = project.getFolder(relativePath.uptoSegment(i));
            if (ancestor == null || ancestor.exists()) {
                continue;
            }
            IPath ancestorLocation = ancestor.getLocation();
            if (ancestorLocation == null || ancestorLocation.toFile().exists()) {
                ancestor.refreshLocal(IResource.DEPTH_ZERO, monitor);
            }
        }

        leaf.refreshLocal(IResource.DEPTH_INFINITE, monitor);
        if (leafPath != null) {
            refreshedPaths.add(leafPath);
        }
        return true;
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

    private static Map<URI, List<BuildTarget>> resolveBuildTargets(Path normalizedRoot, IProgressMonitor monitor) {
        if (isCanceled(monitor)) {
            return null;
        }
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
            return fetchTargetsByProjectUri(connection, monitor);
        }

        URI requestedUri = normalizedRoot.toUri();
        for (Map.Entry<IPath, BuildServerConnection> entry : ImporterPlugin.getBuildServerConnections().entrySet()) {
            if (isCanceled(monitor)) {
                return null;
            }
            Map<URI, List<BuildTarget>> targetsByProjectUri = fetchTargetsByProjectUri(entry.getValue(), monitor);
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

    private static Map<URI, List<BuildTarget>> fetchTargetsByProjectUri(BuildServerConnection connection,
            IProgressMonitor monitor) {
        if (isCanceled(monitor)) {
            return null;
        }
        try {
            CompletableFuture<WorkspaceBuildTargetsResult> future = connection.workspaceBuildTargets();
            WorkspaceBuildTargetsResult result = future != null
                ? future.get(BSP_TARGETS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                : null;
            if (result == null || result.getTargets() == null) {
                return null;
            }
            return Utils.getBuildTargetsMappedByProjectPath(result);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            JavaLanguageServerPlugin.logException(
                "Interrupted while fetching BSP build targets for generated sources refresh", e);
            return null;
        } catch (TimeoutException e) {
            JavaLanguageServerPlugin.logException(
                "Timed out fetching BSP build targets for generated sources refresh", e);
            return null;
        } catch (ExecutionException | RuntimeException e) {
            JavaLanguageServerPlugin.logException(
                "Failed to fetch BSP build targets for generated sources refresh", e);
            return null;
        }
    }

    private static boolean isCanceled(IProgressMonitor monitor) {
        return monitor != null && monitor.isCanceled();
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
