import * as assert from "assert";
import * as sinon from "sinon";
import * as vscode from "vscode";
import { BuildServerController } from "../../../bs/BuildServerController";
import * as compat from "../../../util/compat";
import { getSuiteName } from "../../testUtil";

describe(getSuiteName("BuildServerController generated sources refresh"), () => {
    let controller: BuildServerController | undefined;

    afterEach(() => {
        controller?.dispose();
        controller = undefined;
        sinon.restore();
    });

    function createController(bspEnabled: string, javaActivated: boolean): sinon.SinonStub {
        sinon.stub(vscode.window, "createOutputChannel").returns({
            appendLine: sinon.stub(),
            show: sinon.stub(),
            dispose: sinon.stub(),
        } as unknown as vscode.LogOutputChannel);
        sinon.stub(vscode.languages, "registerDocumentLinkProvider").returns({ dispose: sinon.stub() });
        sinon.stub(vscode.commands, "registerCommand").returns({ dispose: sinon.stub() });
        sinon.stub(vscode.workspace, "onDidChangeConfiguration").returns({ dispose: sinon.stub() });
        sinon.stub(vscode.workspace, "findFiles").resolves([]);
        sinon.stub(vscode.workspace, "getConfiguration").returns({
            get: (key: string, defaultValue?: unknown) =>
                key === "gradle.buildServer.enabled" ? bspEnabled : defaultValue,
        } as unknown as vscode.WorkspaceConfiguration);
        sinon.stub(compat, "isJavaLanguageSupportExtensionActivated").returns(javaActivated);
        const executeCommandStub = sinon.stub(vscode.commands, "executeCommand").resolves();
        controller = new BuildServerController({} as vscode.ExtensionContext);
        return executeCommandStub;
    }

    it("debounces repeated refresh requests per project folder", async () => {
        const executeCommand = createController("on", true);

        controller!.scheduleRefreshGeneratedSources("/workspace/app", 20);
        controller!.scheduleRefreshGeneratedSources("/workspace/app", 20);
        await new Promise((resolve) => setTimeout(resolve, 60));

        assert.strictEqual(executeCommand.callCount, 1);
        assert.deepStrictEqual(executeCommand.firstCall.args, [
            "java.execute.workspaceCommand",
            "java.gradle.refreshGeneratedSources",
            "/workspace/app",
        ]);
    });

    it("skips refresh when Gradle build server is disabled", async () => {
        const executeCommand = createController("off", true);

        controller!.scheduleRefreshGeneratedSources("/workspace/app", 10);
        await new Promise((resolve) => setTimeout(resolve, 40));

        assert.strictEqual(executeCommand.callCount, 0);
    });

    it("skips refresh when redhat.java is not activated", async () => {
        const executeCommand = createController("on", false);

        controller!.scheduleRefreshGeneratedSources("/workspace/app", 10);
        await new Promise((resolve) => setTimeout(resolve, 40));

        assert.strictEqual(executeCommand.callCount, 0);
    });

    it("cancels pending refresh timers on dispose", async () => {
        const executeCommand = createController("on", true);

        controller!.scheduleRefreshGeneratedSources("/workspace/app", 30);
        controller!.dispose();
        await new Promise((resolve) => setTimeout(resolve, 60));

        assert.strictEqual(executeCommand.callCount, 0);
    });
});
