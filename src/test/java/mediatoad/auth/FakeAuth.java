package mediatoad.auth;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import mediatoad.auth.AuthList.AccessType;
import mediatoad.auth.Users.User;

public class FakeAuth {

	private static final AtomicInteger number = new AtomicInteger();

	private static String makeName() {
		return "user" + number.getAndIncrement();
	}

	public static User user() {
		return new User(makeName(), null, null, null);
	}

	public static User userWithPermission(final Permission permission) {
		return new User(makeName(), null, Set.of(permission), null);
	}

	public static User userWithAuthTags(final String... authTags) {
		return new User(makeName(), null, null, Set.of(authTags));
	}

	public static AuthList listOfUsers(final User... users) {
		return AuthList.ofNames(Stream.of(users).map(u -> u.getUsername()).toArray(String[]::new));
	}

	public static AuthList listOfUserWithPermission(final User user, final Permission permission) {
		return AuthList.ofNameAndPermission(user.getUsername(), permission);
	}

	public static AuthList listOfEmpty() {
		return AuthList.ofNames();
	}

	public static AuthList defaultAllUsers(final User... users) {
		return new AuthList(Stream.of(users).map(u -> u.getUsername()).collect(Collectors.toSet()), AccessType.DEFAULT_ALL_USERS);
	}

}
