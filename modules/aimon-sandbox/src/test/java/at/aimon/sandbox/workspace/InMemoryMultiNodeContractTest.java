package at.aimon.sandbox.workspace;

import at.aimon.sandbox.testkit.MultiNodeStoreContract;

/** The multi-node suite on one pair of in-memory stores every node shares — the reference the suite is written to. */
class InMemoryMultiNodeContractTest extends MultiNodeStoreContract {

    @Override
    protected SandboxWorkspaceStore createWorkspaceStore() {
        return new InMemorySandboxWorkspaceStore();
    }

    @Override
    protected SessionOptionsStore createSessionOptionsStore() {
        return new InMemorySessionOptionsStore();
    }
}
