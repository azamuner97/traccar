package org.traccar.game;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * The members of a session for tests, in two ways that are not the same:
 *
 * <ul>
 * <li>Changes ({@link #change}, {@link #add}, {@link #retire}, {@link #rename}, {@link #person}) are setup calls, as
 * the Tool makes them. They complete trackers, copies and groups of the whole session.</li>
 * <li>States ({@link #plan}, {@link #account}, {@link #tracker}, {@link #mirror}, {@link #group}, {@link #retiring})
 * write one row with the statements of the server, and let links and hooks follow. They make what a test starts from
 * and what no setup makes: a session without players, a member without a tracker, a device bound by hand or shared by
 * two sessions, a row that is still retiring. The server has no such call.</li>
 * </ul>
 */
public final class GameSetupFixture {

    private static final Map<String, String> GROUPS = Map.of(
            GameMember.PLAYER, "Player", GameMember.SUPPORTER, "Supporter", GameMember.HUNTER, "Hunter");

    private final GameTransactions transactions;
    private final GameMemberService members;
    private final GamePublisher publisher;
    private final GameSetupService setups;

    public GameSetupFixture(GameTransactions transactions, GameMemberService members, GamePublisher publisher) {
        this.transactions = transactions;
        this.members = members;
        this.publisher = publisher;
        setups = new GameSetupService(transactions, members, publisher);
    }

    // Changes -----------------------------------------------------------------------------------------------

    /** The setup with a changed list of members. Groups without a name get the one of their role. */
    public GameSetup.View change(long session, UnaryOperator<List<GameSetup.Place>> change) throws Exception {
        GameSetup.View view = setups.get(session);
        Map<String, String> groups = new HashMap<>(view.groups());
        GROUPS.forEach((role, name) -> groups.compute(role, (key, value) -> value == null ? name : value));
        List<GameSetup.Place> places = new ArrayList<>(view.members().stream().map(member -> new GameSetup.Place(
                member.id(), member.role(), member.number(), member.displayName(), member.personId())).toList());
        return setups.update(session, new GameSetup.Update(view.revision(), groups, view.realDeviceAccess(),
                change.apply(places)), false);
    }

    private int nextNumber(long session, String role) throws Exception {
        return members.list(session).stream().filter(member -> member.role().equals(role))
                .mapToInt(GameMember::number).max().orElse(0) + 1;
    }

    /** A new member with the next number of its role. */
    public GameMember add(long session, String role, String name, Long account) throws Exception {
        int number = nextNumber(session, role);
        enrol(account);
        change(session, places -> {
            places.add(new GameSetup.Place(null, role, number, name, account));
            return places;
        });
        return members.list(session).stream().filter(member -> member.role().equals(role)
                && member.number() == number).findFirst().orElseThrow();
    }

    /** Retires a member. A session needs a player, so a placeholder follows the last one. */
    public GameMember retire(long session, long member) throws Exception {
        int number = nextNumber(session, GameMember.PLAYER);
        change(session, places -> {
            places.removeIf(place -> place.id() == member);
            if (places.stream().noneMatch(place -> GameMember.PLAYER.equals(place.role()))) {
                places.add(new GameSetup.Place(null, GameMember.PLAYER, number, "Placeholder", null));
            }
            return places;
        });
        return members.get(session, member);
    }

    private GameMember replace(long session, long member, UnaryOperator<GameSetup.Place> change) throws Exception {
        change(session, places -> {
            places.replaceAll(place -> place.id() == member ? change.apply(place) : place);
            return places;
        });
        return members.get(session, member);
    }

    public GameMember rename(long session, long member, String name) throws Exception {
        return replace(session, member, place -> new GameSetup.Place(place.id(), place.role(), place.number(), name,
                place.personId()));
    }

    /** Gives a member to another person, or to nobody. */
    public GameMember person(long session, long member, Long account) throws Exception {
        enrol(account);
        return replace(session, member, place -> new GameSetup.Place(place.id(), place.role(), place.number(),
                place.displayName(), account));
    }

    /** Makes an account a person of the server, whom a setup accepts. */
    public void enrol(Long account) throws Exception {
        if (account != null) {
            transactions.write(transaction -> transaction.exists("SELECT userid FROM tc_game_people WHERE userid = ?",
                    account) ? 0 : transaction.update("INSERT INTO tc_game_people (userid, createdat, signinsfrom)"
                    + " VALUES (?, ?, ?)", account, transaction.now(), transaction.now()));
        }
    }

    // States ------------------------------------------------------------------------------------------------

    /** Writes rows of a session; what a hook or a link makes of them follows, as after a setup. */
    private interface Rows {
        void write(GameTransaction transaction) throws SQLException;
    }

    private GameMember bind(long session, long member, Rows rows) throws Exception {
        return transactions.write(transaction -> {
            transaction.lockSession(session);
            transaction.lockMemberStates(List.of(member));
            GameMember before = GameMemberRepository.find(transaction, session, member).orElseThrow();
            rows.write(transaction);
            Set<Long> accounts = before.userId() == null ? Set.of() : Set.of(before.userId());
            Set<Long> devices = before.trackerId() == null ? Set.of() : Set.of(before.trackerId());
            GameMemberAccess.sync(transaction, publisher, new GameMemberAccess.Former(accounts, devices));
            members.settle(transaction, before);
            transaction.bumpSession();
            return GameMemberRepository.find(transaction, session, member).orElseThrow();
        });
    }

    /** A member without account and tracker, with the next number of its role. */
    public GameMember plan(long session, String role, String name) throws Exception {
        int number = nextNumber(session, role);
        return transactions.write(transaction -> {
            transaction.lockSession(session);
            long id = GameMemberRepository.insert(transaction, session, role, number, name);
            transaction.bumpSession();
            return GameMemberRepository.find(transaction, session, id).orElseThrow();
        });
    }

    /** Lets an account play a member; in an open session at once. */
    public GameMember account(long session, long member, long account) throws Exception {
        return bind(session, member, transaction -> {
            GameMemberAccounts.end(transaction, session, member);
            GameMemberRepository.setUser(transaction, session, member, account);
            if (GamePhaseService.open(transaction, session)) {
                GameMemberAccounts.begin(transaction, session, member, account);
            }
        });
    }

    /** Binds a device by hand as a tracker. */
    public GameMember tracker(long session, long member, long device) throws Exception {
        return bind(session, member, transaction ->
                GameMemberRepository.setTracker(transaction, session, member, device));
    }

    /** Leaves a member without a tracker. */
    public GameMember untracked(long session, long member) throws Exception {
        return bind(session, member, transaction ->
                GameMemberRepository.setTracker(transaction, session, member, null));
    }

    private void rows(long session, Rows rows) throws Exception {
        transactions.write(transaction -> {
            transaction.lockSession(session);
            rows.write(transaction);
            GameMemberAccess.sync(transaction, publisher, GameMemberAccess.Former.NONE);
            transaction.bumpSession();
            return null;
        });
    }

    /** A copy of a member for a role, or of a hunter for one member. */
    public GameResource.Mirror mirror(long session, long device, long source, String role, Long receiver)
            throws Exception {
        rows(session, transaction -> GameResourceRepository.insertMirror(transaction, session, device, source, role,
                receiver));
        return transactions.read(transaction -> GameResourceRepository.mirrorByRoute(transaction, session, source,
                role, receiver).orElseThrow());
    }

    public GameResource.Group group(long session, long group, String purpose, Long member) throws Exception {
        rows(session, transaction -> GameResourceRepository.insertGroup(transaction, session, group, purpose,
                member));
        return transactions.read(transaction -> GameResourceRepository.groupByPurpose(transaction, session, purpose,
                member).orElseThrow());
    }

    /** Leaves a row as the setup of the past left one that it was about to clean up. */
    public void retiring(GameResource.Kind kind, long session, long id) throws Exception {
        rows(session, transaction -> GameResourceRepository.setState(transaction, kind, session, id,
                "retiring"));
    }

}
