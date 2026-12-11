package at.aimon.sandbox.testkit;

import at.aimon.sandbox.workspace.InMemorySandboxWorkspaceStore;
import at.aimon.sandbox.workspace.InMemorySessionOptionsStore;
import at.aimon.sandbox.workspace.SandboxWorkspaceStore;
import at.aimon.sandbox.workspace.SessionOptionsStore;

/** Runs the multi-node suite from the testkit itself, so a broken suite fails here first. */
class InMemoryMultiNodeStoreContractTest extends MultiNodeStoreContract {

    @Override
    protected SandboxWorkspaceStore createWorkspaceStore() {
        return new InMemorySandboxWorkspaceStore();
    }

    @Override
    protected SessionOptionsStore createSessionOptionsStore() {
        return new InMemorySessionOptionsStore();
    }
}
