package net.hydra.core;

import java.util.List;
import java.util.Set;

/**
 * The single place that answers "may this person do this here".
 *
 * <p>Every route asks this class rather than testing a role by hand, so a new endpoint cannot
 * accidentally invent its own weaker rule. Administrators pass everything; everyone else gets
 * exactly the permissions granted for that one server, and nothing is implied by anything else.
 */
public final class Authorizer {

    private final GrantStore grants;

    public Authorizer(GrantStore grants) {
        this.grants = grants;
    }

    public boolean can(PanelTokens.Session session, String instanceId, Permission permission) {
        if (session == null) {
            return false;
        }
        if (session.isAdmin()) {
            return true;
        }
        return grants.permissionsFor(session.userId(), instanceId).contains(permission);
    }

    /** What this person may do on this server, which is what the UI uses to hide dead buttons. */
    public Set<Permission> permissionsFor(PanelTokens.Session session, String instanceId) {
        if (session == null) {
            return Set.of();
        }
        if (session.isAdmin()) {
            return Set.of(Permission.values());
        }
        return grants.permissionsFor(session.userId(), instanceId);
    }

    public boolean canSee(PanelTokens.Session session, String instanceId) {
        return !permissionsFor(session, instanceId).isEmpty();
    }

    /** The subset of servers this person may see at all. */
    public List<Instance> visible(PanelTokens.Session session, List<Instance> all) {
        if (session == null) {
            return List.of();
        }
        if (session.isAdmin()) {
            return List.copyOf(all);
        }
        return all.stream().filter(instance -> canSee(session, instance.id())).toList();
    }
}