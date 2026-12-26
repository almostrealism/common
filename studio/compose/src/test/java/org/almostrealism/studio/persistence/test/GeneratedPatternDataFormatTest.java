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

package org.almostrealism.studio.persistence.test;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import org.almostrealism.audio.api.Audio;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Verifies the wire format of {@code almostrealism.audio.GeneratedPatternData}: a record
 * written by any schema with the same field numbers and types (here one built at run time
 * under another package and message name) reads back field for field, and a record written
 * by the generated class reads under that schema and re-encodes to the same bytes.
 */
public class GeneratedPatternDataFormatTest extends TestSuiteBase {

	/** A schema equal in field numbers and types, declared under another package and name. */
	private static final Descriptor EQUIVALENT = equivalentSchema();

	/** A record written under the equivalent schema reads back with every field, recursively. */
	@Test(timeout = 30000)
	public void readsRecordsOfAnEquivalentSchema() throws InvalidProtocolBufferException {
		DynamicMessage child = record("/patterns/v1.wav", 3, true).build();
		DynamicMessage root = record("", 0, false)
				.addRepeatedField(EQUIVALENT.findFieldByName("children"), child)
				.build();

		Audio.GeneratedPatternData read = Audio.GeneratedPatternData.parseFrom(root.toByteArray());

		Assert.assertEquals("", read.getAudioFile());
		Assert.assertFalse("a root without a pattern reads without one", read.hasPattern());
		Assert.assertEquals(1, read.getChildrenCount());

		Audio.GeneratedPatternData node = read.getChildren(0);
		Assert.assertEquals("/patterns/v1.wav", node.getAudioFile());
		Assert.assertEquals("Drums", node.getChannelName());
		Assert.assertEquals(List.of(1, 4), node.getChannelsList());
		Assert.assertEquals(122.5, node.getBpm(), 0.0);
		Assert.assertEquals(4.0, node.getMeasures(), 0.0);
		Assert.assertEquals(7.75, node.getDuration(), 0.0);
		Assert.assertEquals(3L, node.getGenerationTime());
		Assert.assertEquals(List.of(0.25, 0.5, 0.75), node.getGenomeParametersList());
		Assert.assertTrue("a present, empty pattern stays present", node.hasPattern());
		Assert.assertEquals(0, node.getPattern().getElementsCount());
	}

	/** A record written by the generated class reads under the equivalent schema and re-encodes identically. */
	@Test(timeout = 30000)
	public void writesRecordsAnEquivalentSchemaReads() throws InvalidProtocolBufferException {
		Audio.GeneratedPatternData written = Audio.GeneratedPatternData.newBuilder()
				.setChannelName("Bass")
				.addAllChannels(List.of(2))
				.setBpm(90)
				.setMeasures(8)
				.setDuration(21.3)
				.setGenerationTime(1250)
				.addAllGenomeParameters(List.of(0.1, 0.9))
				.setPattern(Audio.PatternData.getDefaultInstance())
				.addChildren(Audio.GeneratedPatternData.newBuilder().setAudioFile("/patterns/b.wav"))
				.build();

		DynamicMessage read = DynamicMessage.parseFrom(EQUIVALENT, written.toByteArray());
		Assert.assertEquals("Bass", read.getField(EQUIVALENT.findFieldByName("channel_name")));
		Assert.assertEquals(1250L, read.getField(EQUIVALENT.findFieldByName("generation_time")));
		Assert.assertEquals(1, read.getRepeatedFieldCount(EQUIVALENT.findFieldByName("children")));
		Assert.assertArrayEquals(written.toByteArray(), read.toByteArray());
	}

	/** Unset scalars and an absent pattern are not written: an empty record is zero bytes. */
	@Test(timeout = 30000)
	public void unsetFieldsAreNotWritten() {
		Assert.assertEquals(0, Audio.GeneratedPatternData.getDefaultInstance().toByteArray().length);
		Assert.assertEquals(0, DynamicMessage.getDefaultInstance(EQUIVALENT).toByteArray().length);
	}

	/** Builds a record under the equivalent schema; a positive time also marks a non-root node. */
	private static DynamicMessage.Builder record(String audioFile, long generationTime, boolean withPattern) {
		DynamicMessage.Builder record = DynamicMessage.newBuilder(EQUIVALENT)
				.setField(EQUIVALENT.findFieldByName("audio_file"), audioFile);
		if (!withPattern) return record;

		record.setField(EQUIVALENT.findFieldByName("channel_name"), "Drums")
				.setField(EQUIVALENT.findFieldByName("bpm"), 122.5)
				.setField(EQUIVALENT.findFieldByName("measures"), 4.0)
				.setField(EQUIVALENT.findFieldByName("duration"), 7.75)
				.setField(EQUIVALENT.findFieldByName("generation_time"), generationTime)
				.setField(EQUIVALENT.findFieldByName("pattern"), Audio.PatternData.getDefaultInstance());
		List.of(1, 4).forEach(c -> record.addRepeatedField(EQUIVALENT.findFieldByName("channels"), c));
		List.of(0.25, 0.5, 0.75).forEach(p ->
				record.addRepeatedField(EQUIVALENT.findFieldByName("genome_parameters"), p));
		return record;
	}

	/** Builds the equivalent schema at run time, depending on {@code audio.proto} for the pattern. */
	private static Descriptor equivalentSchema() {
		String self = ".equivalent.schema.PatternTreeRecord";
		DescriptorProto message = DescriptorProto.newBuilder().setName("PatternTreeRecord")
				.addField(field("audio_file", 1, FieldDescriptorProto.Type.TYPE_STRING, false, null))
				.addField(field("channel_name", 2, FieldDescriptorProto.Type.TYPE_STRING, false, null))
				.addField(field("channels", 3, FieldDescriptorProto.Type.TYPE_INT32, true, null))
				.addField(field("bpm", 4, FieldDescriptorProto.Type.TYPE_DOUBLE, false, null))
				.addField(field("measures", 5, FieldDescriptorProto.Type.TYPE_DOUBLE, false, null))
				.addField(field("duration", 6, FieldDescriptorProto.Type.TYPE_DOUBLE, false, null))
				.addField(field("generation_time", 7, FieldDescriptorProto.Type.TYPE_INT64, false, null))
				.addField(field("genome_parameters", 8, FieldDescriptorProto.Type.TYPE_DOUBLE, true, null))
				.addField(field("pattern", 9, FieldDescriptorProto.Type.TYPE_MESSAGE, false,
						"." + Audio.PatternData.getDescriptor().getFullName()))
				.addField(field("children", 10, FieldDescriptorProto.Type.TYPE_MESSAGE, true, self))
				.build();

		FileDescriptorProto file = FileDescriptorProto.newBuilder()
				.setName("equivalent/pattern_tree.proto")
				.setPackage("equivalent.schema")
				.setSyntax("proto3")
				.addDependency(Audio.getDescriptor().getName())
				.addMessageType(message)
				.build();

		try {
			return Descriptors.FileDescriptor
					.buildFrom(file, new Descriptors.FileDescriptor[] { Audio.getDescriptor() })
					.findMessageTypeByName("PatternTreeRecord");
		} catch (Descriptors.DescriptorValidationException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Defines one field of the equivalent schema. */
	private static FieldDescriptorProto field(String name, int number, FieldDescriptorProto.Type type,
											  boolean repeated, String typeName) {
		FieldDescriptorProto.Builder field = FieldDescriptorProto.newBuilder()
				.setName(name)
				.setNumber(number)
				.setType(type)
				.setLabel(repeated ? FieldDescriptorProto.Label.LABEL_REPEATED : FieldDescriptorProto.Label.LABEL_OPTIONAL);
		if (typeName != null) field.setTypeName(typeName);
		return field.build();
	}
}
