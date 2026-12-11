package at.aimon.sandbox.workspace;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import org.junit.jupiter.api.Nested;

import at.aimon.core.agent.session.SessionId;
import at.aimon.sandbox.testkit.MultiNodeStoreContract;
import at.aimon.sandbox.testkit.SandboxWorkspaceStoreContract;
import at.aimon.sandbox.testkit.SessionOptionsStoreContract;

/**
 * Both store contracts over stores whose every record goes through {@link SandboxRecordCodec} on the way in and out —
 * what a host's persistent store that keeps the codec's body does. A field the codec forgets fails the contracts'
 * every-field checks.
 */
class CodecBackedStoreContractTest {

    private static SandboxWorkspace viaBody(SandboxWorkspace record) {
        return SandboxRecordCodec.decodeWorkspace(SandboxRecordCodec.encodeWorkspace(record), record.version());
    }

    private static SessionSandboxOptions viaBody(SessionSandboxOptions record) {
        return SandboxRecordCodec.decodeSessionOptions(SandboxRecordCodec.encodeSessionOptions(record),
                record.version());
    }

    @Nested
    class Workspaces extends SandboxWorkspaceStoreContract {
        @Override
        protected SandboxWorkspaceStore createStore() {
            return workspaceStore();
        }
    }

    @Nested
    class SessionOptions extends SessionOptionsStoreContract {
        @Override
        protected SessionOptionsStore createStore() {
            return sessionOptionsStore();
        }
    }

    @Nested
    class MultiNode extends MultiNodeStoreContract {
        @Override
        protected SandboxWorkspaceStore createWorkspaceStore() {
            return workspaceStore();
        }

        @Override
        protected SessionOptionsStore createSessionOptionsStore() {
            return sessionOptionsStore();
        }
    }

    static SandboxWorkspaceStore workspaceStore() {
        {
            final InMemorySandboxWorkspaceStore delegate = new InMemorySandboxWorkspaceStore();
            return new SandboxWorkspaceStore() {
                @Override
                public Optional<SandboxWorkspace> find(SandboxWorkspaceId id) {
                    return delegate.find(id).map(CodecBackedStoreContractTest::viaBody);
                }

                @Override
                public SandboxWorkspace createIfAbsent(SandboxWorkspace initial) {
                    return viaBody(delegate.createIfAbsent(viaBody(initial)));
                }

                @Override
                public SandboxWorkspace update(SandboxWorkspaceId id, long expectedVersion, SandboxWorkspace next) {
                    return viaBody(delegate.update(id, expectedVersion, viaBody(next)));
                }

                @Override
                public void delete(SandboxWorkspaceId id, long expectedVersion) {
                    delegate.delete(id, expectedVersion);
                }

                @Override
                public List<SandboxWorkspace> scan(WorkspaceScan scan) {
                    return delegate.scan(scan).stream().map(CodecBackedStoreContractTest::viaBody).toList();
                }
            };
        }
    }

    static SessionOptionsStore sessionOptionsStore() {
        {
            final InMemorySessionOptionsStore delegate = new InMemorySessionOptionsStore();
            return new SessionOptionsStore() {
                @Override
                public Optional<SessionSandboxOptions> find(SessionId session) {
                    return delegate.find(session).map(CodecBackedStoreContractTest::viaBody);
                }

                @Override
                public SessionSandboxOptions put(SessionSandboxOptions options, OptionalLong expectedVersion) {
                    return viaBody(delegate.put(viaBody(options), expectedVersion));
                }

                @Override
                public void delete(SessionId session, long expectedVersion) {
                    delegate.delete(session, expectedVersion);
                }

                @Override
                public Page<SessionSandboxOptions, SessionId> byWorkspace(SandboxWorkspaceId id,
                        Optional<SessionId> after, int limit) {
                    final Page<SessionSandboxOptions, SessionId> page = delegate.byWorkspace(id, after, limit);
                    return Page.of(page.items().stream().map(CodecBackedStoreContractTest::viaBody).toList(),
                            page.next().orElse(null));
                }

                @Override
                public Page<SandboxWorkspaceId, SandboxWorkspaceId> workspaces(Optional<SandboxWorkspaceId> after,
                        int limit) {
                    return delegate.workspaces(after, limit);
                }

                @Override
                public Page<SessionSandboxOptions, SessionId> sessions(Optional<SessionId> after, int limit) {
                    final Page<SessionSandboxOptions, SessionId> page = delegate.sessions(after, limit);
                    return Page.of(page.items().stream().map(CodecBackedStoreContractTest::viaBody).toList(),
                            page.next().orElse(null));
                }

                @Override
                public int deleteByWorkspace(SandboxWorkspaceId id) {
                    return delegate.deleteByWorkspace(id);
                }
            };
        }
    }
}
