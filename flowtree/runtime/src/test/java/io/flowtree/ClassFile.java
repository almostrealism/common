/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A compiled Java class, read from its class file: the classes it refers to, the methods it
 * calls, the string constants it holds and the names of the fields and methods it declares.
 *
 * <p>Only the constant pool and the member table are read, which is all a reference check
 * needs. Comments and javadoc never reach a class file, so a {@code {@link ...}} to a class
 * is not a reference here, while a compile-time constant read from another class is: javac
 * copies its value into this class's string constants.</p>
 *
 * @author Michael Murray
 */
public final class ClassFile {

	/** A class name inside a field, method or generic signature descriptor. */
	private static final Pattern DESCRIBED_CLASS = Pattern.compile("L([\\w$]+(?:/[\\w$]+)+)[;<]");

	/** The binary name of this class, with {@code /} separators. */
	private final String name;

	/** The binary names of the classes this class refers to. */
	private final Set<String> referencedClasses;

	/** The methods this class calls, each as {@code owner.name}. */
	private final Set<String> calledMethods;

	/** The string constants of this class. */
	private final List<String> strings;

	/** The names of the fields and methods this class declares. */
	private final Set<String> memberNames;

	/**
	 * Reads a class file.
	 *
	 * @param bytes the content of the class file
	 */
	public ClassFile(byte[] bytes) {
		try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
			if (in.readInt() != 0xCAFEBABE) {
				throw new IllegalArgumentException("Not a class file");
			}

			in.readUnsignedShort();
			in.readUnsignedShort();

			int count = in.readUnsignedShort();
			int[] tags = new int[count];
			int[] first = new int[count];
			int[] second = new int[count];
			String[] utf = new String[count];

			for (int i = 1; i < count; i++) {
				tags[i] = in.readUnsignedByte();
				switch (tags[i]) {
					case 1 -> utf[i] = in.readUTF();
					case 3, 4 -> in.readInt();
					case 5, 6 -> {
						in.readLong();
						i++;
					}
					case 7, 8, 16, 19, 20 -> first[i] = in.readUnsignedShort();
					case 15 -> {
						in.readUnsignedByte();
						first[i] = in.readUnsignedShort();
					}
					case 9, 10, 11, 12, 17, 18 -> {
						first[i] = in.readUnsignedShort();
						second[i] = in.readUnsignedShort();
					}
					default -> throw new IllegalArgumentException("Unknown constant tag " + tags[i]);
				}
			}

			Set<Integer> stringContents = new TreeSet<>();
			Set<String> classes = new TreeSet<>();
			Set<String> methods = new TreeSet<>();
			List<String> constants = new ArrayList<>();

			for (int i = 1; i < count; i++) {
				if (tags[i] == 8) {
					stringContents.add(first[i]);
					constants.add(utf[first[i]]);
				} else if (tags[i] == 7) {
					appendClassName(utf[first[i]], classes);
				} else if (tags[i] == 10 || tags[i] == 11) {
					methods.add(utf[first[first[i]]] + "." + utf[first[second[i]]]);
				}
			}

			for (int i = 1; i < count; i++) {
				if (tags[i] == 1 && !stringContents.contains(i)) {
					Matcher m = DESCRIBED_CLASS.matcher(utf[i]);
					while (m.find()) classes.add(m.group(1));
				}
			}

			in.readUnsignedShort();
			this.name = utf[first[in.readUnsignedShort()]];
			in.readUnsignedShort();
			in.skipBytes(2 * in.readUnsignedShort());

			Set<String> members = new TreeSet<>();
			appendMemberNames(in, utf, members);
			appendMemberNames(in, utf, members);

			classes.remove(name);
			this.referencedClasses = Collections.unmodifiableSet(classes);
			this.calledMethods = Collections.unmodifiableSet(methods);
			this.strings = Collections.unmodifiableList(constants);
			this.memberNames = Collections.unmodifiableSet(members);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Returns the binary name of this class, with {@code /} separators. */
	public String getName() { return name; }

	/**
	 * Returns the binary name of the top-level class this class is part of, which is this
	 * class's own name unless it is a nested, local or anonymous class.
	 */
	public String getTopLevelName() {
		int nested = name.indexOf('$');
		return nested < 0 ? name : name.substring(0, nested);
	}

	/** Returns the binary names of the classes this class refers to, with {@code /} separators. */
	public Set<String> getReferencedClasses() { return referencedClasses; }

	/**
	 * Returns whether this class refers to a class, or to any class of a package.
	 *
	 * @param classOrPackage a binary class name, or a package name ending in {@code /},
	 *                       with {@code /} separators
	 */
	public boolean refersTo(String classOrPackage) {
		return referencedClasses.stream().anyMatch(r ->
				classOrPackage.endsWith("/") ? r.startsWith(classOrPackage) : r.equals(classOrPackage));
	}

	/**
	 * Returns whether this class calls a method.
	 *
	 * @param method the method, as {@code owner.name} with {@code /} separators
	 */
	public boolean calls(String method) {
		return calledMethods.contains(method);
	}

	/**
	 * Returns the string constants of this class that contain any of the given fragments.
	 *
	 * @param fragments the text to look for
	 */
	public List<String> getStringsContaining(List<String> fragments) {
		return strings.stream().filter(s -> fragments.stream().anyMatch(s::contains)).toList();
	}

	/**
	 * Returns the fields and methods of this class whose names contain any of the given words,
	 * ignoring case.
	 *
	 * @param words the words to look for, in lower case
	 */
	public List<String> getMembersNamed(List<String> words) {
		return memberNames.stream()
				.filter(m -> words.stream().anyMatch(m.toLowerCase(Locale.ROOT)::contains))
				.toList();
	}

	/**
	 * Returns whether this class is in the given package or one of its sub-packages.
	 *
	 * @param packageName the package, with {@code /} separators
	 */
	public boolean isIn(String packageName) {
		return name.startsWith(packageName + "/");
	}

	/**
	 * Reads every class file under a class-path entry: a directory of class files or a jar.
	 *
	 * @param root the class-path entry
	 * @return the classes it holds
	 */
	public static List<ClassFile> readAll(Path root) {
		List<ClassFile> classes = new ArrayList<>();

		try {
			if (Files.isDirectory(root)) {
				try (Stream<Path> files = Files.walk(root)) {
					for (Path file : (Iterable<Path>) files::iterator) {
						if (file.toString().endsWith(".class")) {
							classes.add(new ClassFile(Files.readAllBytes(file)));
						}
					}
				}
			} else {
				try (JarFile jar = new JarFile(root.toFile())) {
					Enumeration<JarEntry> entries = jar.entries();
					while (entries.hasMoreElements()) {
						JarEntry entry = entries.nextElement();
						if (!entry.getName().endsWith(".class")) continue;

						try (InputStream in = jar.getInputStream(entry)) {
							classes.add(new ClassFile(in.readAllBytes()));
						}
					}
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}

		classes.removeIf(c -> c.getName().equals("module-info") || c.getName().endsWith("/package-info"));
		return classes;
	}

	/**
	 * Adds the class a {@code CONSTANT_Class} entry names to a set, taking the element type of
	 * an array class and ignoring arrays of primitives.
	 */
	private static void appendClassName(String entry, Set<String> classes) {
		if (!entry.startsWith("[")) {
			classes.add(entry);
			return;
		}

		Matcher m = DESCRIBED_CLASS.matcher(entry);
		while (m.find()) classes.add(m.group(1));
	}

	/**
	 * Reads a field or method table, adding the name of each member to a set and skipping its
	 * attributes.
	 */
	private static void appendMemberNames(DataInputStream in, String[] utf, Set<String> names) throws IOException {
		int members = in.readUnsignedShort();
		for (int i = 0; i < members; i++) {
			in.readUnsignedShort();
			names.add(utf[in.readUnsignedShort()]);
			in.readUnsignedShort();

			int attributes = in.readUnsignedShort();
			for (int a = 0; a < attributes; a++) {
				in.readUnsignedShort();
				in.skipBytes(in.readInt());
			}
		}
	}
}
