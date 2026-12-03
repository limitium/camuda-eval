package limitium.art.camunda.backend.git;

import org.eclipse.jgit.lib.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Moves several refs as one action, here and on the remote, or none of them.
 *
 * <p>Every step that can fail for a reason of substance (merging, tests) happened before this runs;
 * what remains is pointer updates. Locally each is a compare-and-swap against the value read when
 * the action was computed; on the remote they go through the {@link RemoteGateway}: each a
 * compare-and-swap against what this instance last saw there, never forced, and two or more in one
 * atomic push — a remote that cannot do that refuses the whole action rather than taking part of it.
 * If anything is refused — a line moved here, another instance moved it there, the remote is
 * unreachable or not atomic — the local moves are swapped back and the caller is told which, so the
 * person can look again. Should a swap back itself fail, that is said too, never hidden.
 */
final class RefTransaction {

    private static final Logger log = LoggerFactory.getLogger(RefTransaction.class);

    static final class Move {
        final String ref;
        /** Null when the ref is created. */
        final ObjectId from;
        /** Null when the ref is removed. */
        final ObjectId to;

        Move(String ref, ObjectId from, ObjectId to) {
            this.ref = ref;
            this.from = from;
            this.to = to;
        }
    }

    /**
     * MOVED (changed here), REMOTE_REFUSED (changed there), REMOTE_UNREACHABLE, REMOTE_NOT_ATOMIC, or
     * UNDO_FAILED (refused, and a ref could not be put back here).
     */
    static final class Refused extends RuntimeException {
        final String code;

        Refused(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private RefTransaction() {
    }

    static void apply(GitRuleStore store, List<Move> moves) throws IOException {
        apply(store, moves, true);
    }

    /**
     * @param serialise take the server-wide ref lock. A save moves only its own space's branch while
     *                  holding that space's lock, which already excludes creating or removing it; taking
     *                  the ref lock there would invert the lock order.
     */
    static void apply(GitRuleStore store, List<Move> moves, boolean serialise) throws IOException {
        SharedRepository shared = store.shared();
        ReentrantLock refLock = serialise ? shared.refLock : null;
        if (refLock != null) {
            refLock.lock();
        }
        try {
            List<Move> done = new ArrayList<>();
            for (Move move : moves) {
                if (!shared.cas(move.ref, move.from, move.to)) {
                    undo(shared, done, short_(move.ref) + " changed while this was being prepared; nothing was changed — look again");
                    throw new Refused("MOVED", short_(move.ref) + " changed while this was being prepared; nothing was changed — look again");
                }
                done.add(move);
            }
            if (store.gateway().enabled()) {
                RemoteGateway.Outcome outcome;
                try {
                    outcome = store.gateway().move(moves);
                } catch (IOException | RuntimeException e) {
                    undo(shared, done, "nothing was sent: " + e.getMessage());
                    throw e;
                }
                if (!outcome.allDone()) {
                    Refused refused = refusal(outcome);
                    undo(shared, done, refused.getMessage());
                    throw refused;
                }
            }
            List<String> created = new ArrayList<>();
            for (Move move : moves) {
                store.gateway().clearNotSent(move.ref);
                if (move.to != null) {
                    created.add(move.ref);
                }
            }
            // A ref this made (a closed line recreated by a fix) is no longer one to remove.
            store.gateway().created(created);
        } finally {
            if (refLock != null) {
                refLock.unlock();
            }
        }
    }

    private static Refused refusal(RemoteGateway.Outcome outcome) {
        if (outcome.notAtomic) {
            return new Refused("REMOTE_NOT_ATOMIC", "the shared repository cannot move several branches in one step (it does not"
                    + " support atomic push), and moving them one by one could leave some moved and others not;"
                    + " nothing was changed");
        }
        if (outcome.unreachable != null) {
            return new Refused("REMOTE_UNREACHABLE", "the shared repository could not be reached, so nothing was changed here either: "
                    + outcome.unreachable);
        }
        List<String> names = new ArrayList<>();
        for (String ref : outcome.changedThere) {
            names.add(short_(ref));
        }
        if (!names.isEmpty()) {
            return new Refused("REMOTE_REFUSED", "another instance changed " + String.join(", ", names) + " first; nothing was changed — look again");
        }
        java.util.Map.Entry<String, String> first = outcome.refused.entrySet().iterator().next();
        return new Refused("REMOTE_REFUSED", "the shared repository refused " + short_(first.getKey()) + " (" + first.getValue()
                + "); nothing was changed");
    }

    /** Swaps the moves made so far back; a ref that moved meanwhile cannot be, and that is reported, not ignored. */
    private static void undo(SharedRepository shared, List<Move> done, String why) throws IOException {
        List<String> stuck = new ArrayList<>();
        for (int i = done.size() - 1; i >= 0; i--) {
            Move move = done.get(i);
            if (!shared.cas(move.ref, move.to, move.from)) {
                stuck.add(short_(move.ref));
            }
        }
        if (!stuck.isEmpty()) {
            log.error("{}; and {} could not be put back here", why, stuck);
            throw new Refused("UNDO_FAILED", why + " — but " + String.join(", ", stuck) + (stuck.size() == 1 ? " was" : " were")
                    + " changed here meanwhile and could not be put back, so " + (stuck.size() == 1 ? "it does" : "they do")
                    + " not point where " + (stuck.size() == 1 ? "it" : "they") + " did; look at " + (stuck.size() == 1 ? "it" : "them")
                    + " before going on");
        }
    }

    private static String short_(String ref) {
        return ref.replaceFirst("^refs/(heads|tags)/", "");
    }
}
