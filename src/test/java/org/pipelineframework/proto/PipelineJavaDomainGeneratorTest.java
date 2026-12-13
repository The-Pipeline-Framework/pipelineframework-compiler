/*
 * Copyright (c) 2026 Mariano Barcia
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.pipelineframework.proto;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.config.template.PipelineIdlSnapshot;
import org.pipelineframework.config.template.PipelineTemplateConfigLoader;

class PipelineJavaDomainGeneratorTest {

  @TempDir
  Path tempDir;

  @Test
  void generatesFromYmlAndRemovesStaleJavaSources() throws Exception {
    Path moduleDir = tempDir.resolve("module");
    Files.createDirectories(moduleDir);
    Path config = moduleDir.resolve("payments.yml");
    copyFixture("pipeline.yaml", config);
    copyFixture("pipeline.idl.json", moduleDir.resolve("payments.idl.json"));
    Path outputDir = moduleDir.resolve("generated-domain");
    Path staleSource = outputDir.resolve("stale/RetiredDomain.java");
    Files.createDirectories(staleSource.getParent());
    Files.writeString(staleSource, "class RetiredDomain {}\n");

    new PipelineJavaDomainGenerator().generate(moduleDir, Optional.of(config), Optional.of(outputDir));

    assertFalse(Files.exists(staleSource));
    try (var generatedSources = Files.walk(outputDir)) {
      assertTrue(generatedSources.anyMatch(path -> path.getFileName().toString().endsWith(".java")));
    }
  }

  @Test
  void usesProtocMapAccessorsForFieldsWithUnderscoresDigitsAndReservedNames() throws Exception {
    Path configPath = tempDir.resolve("pipeline.tpl");
    Files.writeString(configPath, """
        module com.example
        app "Map accessors" via grpc on compute

        record Request
          partner_s3attributes: map<string, string>
          serialized_size: map<string, string>

        pipeline of Request: main
          process Request
        """);
    var config = new PipelineTemplateConfigLoader().load(configPath);
    var plan = new PipelineGenerationPlan(config.basePackage(), config.typeModel(), PipelineIdlSnapshot.from(config));
    String adapters = new PipelineJavaDomainRenderer().render(plan).stream()
        .filter(source -> source.relativePath().getFileName().toString().equals("PipelineDomainProtoAdapters.java"))
        .findFirst().orElseThrow().content();
    assertTrue(adapters.contains("builder.putAllPartnerS3Attributes(value.partner_s3attributes())"));
    assertTrue(adapters.contains("value.getPartnerS3AttributesMap()"));
    assertTrue(adapters.contains("builder.putAllSerializedSize_(value.serialized_size())"));
    assertTrue(adapters.contains("value.getSerializedSize_Map()"));
  }

  private void copyFixture(String fixtureName, Path target) throws IOException {
    String resourcePath = "/org/pipelineframework/proto/csv-payments/" + fixtureName;
    try (InputStream fixture = getClass().getResourceAsStream(resourcePath)) {
      if (fixture == null) {
        throw new IOException("Missing compiler test fixture " + resourcePath);
      }
      Files.copy(fixture, target);
    }
  }
}
