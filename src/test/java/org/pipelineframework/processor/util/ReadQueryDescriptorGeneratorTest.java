/*
 * Copyright (c) 2023-2026 Mariano Barcia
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

package org.pipelineframework.processor.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.Processor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.annotation.processing.SupportedSourceVersion;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.config.pipeline.PipelineJson;
import org.pipelineframework.orchestrator.release.PipelineReadQueriesDescriptor;
import org.pipelineframework.orchestrator.release.PipelineReadQueryDescriptor;
import org.pipelineframework.processor.PipelineStepProcessor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReadQueryDescriptorGeneratorTest {

    @TempDir
    Path tempDir;

    @Test
    void emitsDeterministicDescriptorForRichPostQueryWithValidationAndUniUnwrapping() throws Exception {
        String source = """
            package com.example.read;

            import java.math.BigDecimal;
            import java.math.BigInteger;
            import java.net.URI;
            import java.time.Duration;
            import java.time.Instant;
            import java.time.LocalDate;
            import java.time.LocalTime;
            import java.util.List;
            import java.util.Map;
            import java.util.Optional;
            import java.util.Set;
            import java.util.UUID;

            import com.fasterxml.jackson.annotation.JsonIgnore;
            import com.fasterxml.jackson.annotation.JsonProperty;
            import io.smallrye.mutiny.Uni;
            import jakarta.validation.constraints.Max;
            import jakarta.validation.constraints.Min;
            import jakarta.validation.constraints.NotBlank;
            import jakarta.validation.constraints.NotEmpty;
            import jakarta.validation.constraints.NotNull;
            import jakarta.validation.constraints.Pattern;
            import jakarta.validation.constraints.Size;
            import jakarta.ws.rs.HeaderParam;
            import jakarta.ws.rs.POST;
            import jakarta.ws.rs.Path;
            import jakarta.ws.rs.core.Context;
            import org.jboss.resteasy.reactive.RestResponse;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries")
            public class OrderQueryResource {

                public enum Status { PENDING, SETTLED, CANCELLED }

                public record Filter(
                    @NotNull UUID accountId,
                    @NotBlank @Size(min = 2, max = 32) @Pattern(regexp = "^[A-Z0-9-]+$") String reference,
                    @Min(1) @Max(500) int limit,
                    Optional<LocalDate> since,
                    @NotEmpty Set<Status> statuses,
                    @JsonProperty(value = "meta_tags", required = true) Map<String, String> tags,
                    @JsonIgnore String internalOnly
                ) {}

                public record OrderRow(
                    @NotNull UUID orderId,
                    @NotNull Instant createdAt,
                    LocalTime cutoff,
                    Duration sla,
                    URI receiptUrl,
                    BigInteger sequence,
                    BigDecimal totalAmount,
                    byte[] checksum,
                    @NotNull Status status
                ) {}

                public record PageResult<T>(
                    @NotNull List<T> items,
                    long totalCount
                ) {}

                @POST
                @Path("/search-orders")
                @ReadQuery(
                    value = "search-orders",
                    summary = "Search orders",
                    description = "Returns paginated order records matching the supplied filter"
                )
                public Uni<RestResponse<PageResult<OrderRow>>> searchOrders(
                    Filter filter,
                    @HeaderParam("X-Correlation-Id") String correlationId,
                    @Context Object requestContext
                ) {
                    return null;
                }
            }
            """;

        CompilationResult first = compile("rich-first", Map.of("com/example/read/OrderQueryResource.java", source));
        assertTrue(first.success(), first.diagnosticsSummary());
        Path descriptorPath = first.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH);
        assertTrue(Files.exists(descriptorPath), "read-queries.json must be emitted");

        byte[] firstBytes = Files.readAllBytes(descriptorPath);
        PipelineReadQueriesDescriptor parsed = PipelineJson.mapper().readValue(
            firstBytes, PipelineReadQueriesDescriptor.class);
        assertEquals(1, parsed.schemaVersion());
        assertEquals("sha256:" + parsed.descriptorHash(), parsed.descriptorVersion());
        assertEquals(1, parsed.queries().size());

        PipelineReadQueryDescriptor query = parsed.queries().getFirst();
        assertEquals("search-orders", query.queryId());
        assertEquals("/app/queries/search-orders", query.path());
        assertEquals(List.of("POST"), query.methods());
        assertEquals("Search orders", query.summary());
        assertEquals("Returns paginated order records matching the supplied filter", query.description());

        Map<String, Object> inputSchema = query.inputSchema();
        assertEquals("object", inputSchema.get("type"));
        assertEquals(false, inputSchema.get("additionalProperties"));
        assertEquals(List.of("accountId", "limit", "meta_tags", "reference", "statuses"), inputSchema.get("required"));

        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> inputProps = (Map<String, Map<String, Object>>) inputSchema.get("properties");
        assertFalse(inputProps.containsKey("internalOnly"));
        assertEquals(Map.of("format", "uuid", "type", "string"), inputProps.get("accountId"));
        assertEquals(
            Map.of("maxLength", 32, "minLength", 2, "pattern", "^[A-Z0-9-]+$", "type", "string"),
            inputProps.get("reference"));
        assertEquals(
            Map.of("format", "int32", "maximum", 500, "minimum", 1, "type", "integer"),
            inputProps.get("limit"));
        assertEquals(Map.of("format", "date", "type", List.of("string", "null")), inputProps.get("since"));
        assertEquals(
            Map.of(
                "items", Map.of("enum", List.of("PENDING", "SETTLED", "CANCELLED"), "type", "string"),
                "minItems", 1,
                "type", "array",
                "uniqueItems", true),
            inputProps.get("statuses"));
        assertEquals(
            Map.of("additionalProperties", Map.of("type", "string"), "type", "object"),
            inputProps.get("meta_tags"));

        Map<String, Object> outputSchema = query.outputSchema();
        assertEquals("object", outputSchema.get("type"));
        assertEquals(List.of("items", "totalCount"), outputSchema.get("required"));
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> outProps = (Map<String, Map<String, Object>>) outputSchema.get("properties");
        assertEquals(Map.of("format", "int64", "type", "integer"), outProps.get("totalCount"));
        @SuppressWarnings("unchecked")
        Map<String, Object> rowSchema = (Map<String, Object>) outProps.get("items").get("items");
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> rowProps = (Map<String, Map<String, Object>>) rowSchema.get("properties");
        assertEquals(Map.of("format", "date-time", "type", "string"), rowProps.get("createdAt"));
        assertEquals(Map.of("format", "time", "type", List.of("string", "null")), rowProps.get("cutoff"));
        assertEquals(Map.of("format", "duration", "type", List.of("string", "null")), rowProps.get("sla"));
        assertEquals(Map.of("format", "uri", "type", List.of("string", "null")), rowProps.get("receiptUrl"));
        assertEquals(Map.of("type", List.of("integer", "null")), rowProps.get("sequence"));
        assertEquals(Map.of("type", List.of("number", "null")), rowProps.get("totalAmount"));
        assertEquals(
            Map.of("contentEncoding", "base64", "type", List.of("string", "null")),
            rowProps.get("checksum"));

        // Repeat compilation must emit byte-identical output.
        CompilationResult second = compile("rich-second", Map.of("com/example/read/OrderQueryResource.java", source));
        assertTrue(second.success(), second.diagnosticsSummary());
        byte[] secondBytes = Files.readAllBytes(second.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH));
        assertArrayEquals(firstBytes, secondBytes);
    }

    @Test
    void emitsGetWithQueryParamsAndZeroParamGetAndSortedQueryOrder() throws Exception {
        String source = """
            package com.example.read;

            import java.util.List;
            import java.util.Optional;
            import java.util.Set;
            import java.util.UUID;

            import jakarta.validation.constraints.Max;
            import jakarta.validation.constraints.Min;
            import jakarta.validation.constraints.NotBlank;
            import jakarta.ws.rs.DefaultValue;
            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.HeaderParam;
            import jakarta.ws.rs.Path;
            import jakarta.ws.rs.QueryParam;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries/")
            public class CatalogQueries {

                public enum Region { EU, US }

                public record Summary(String code) {}

                @GET
                @Path("zeta-empty")
                @ReadQuery("zeta-empty")
                public List<String> listAll() {
                    return List.of();
                }

                @GET
                @Path("/alpha-filter")
                @ReadQuery(value = "alpha-filter", summary = "Filter catalog")
                public Summary filter(
                    @QueryParam("term") @NotBlank String term,
                    @QueryParam("page") int page,
                    @QueryParam("limit") @DefaultValue("25") @Min(1) @Max(100) int limit,
                    @QueryParam("ownerId") Optional<UUID> ownerId,
                    @QueryParam("tags") List<String> tags,
                    @QueryParam("regions") Set<Region> regions,
                    @HeaderParam("Accept-Language") String lang
                ) {
                    return null;
                }
            }
            """;

        CompilationResult result = compile("get-queries", Map.of("com/example/read/CatalogQueries.java", source));
        assertTrue(result.success(), result.diagnosticsSummary());

        PipelineReadQueriesDescriptor descriptor = parseDescriptor(result);
        assertEquals(List.of("alpha-filter", "zeta-empty"),
            descriptor.queries().stream().map(PipelineReadQueryDescriptor::queryId).toList());

        PipelineReadQueryDescriptor alpha = descriptor.queries().get(0);
        assertEquals(List.of("GET"), alpha.methods());
        assertEquals("Filter catalog", alpha.summary());
        assertEquals("", alpha.description());
        assertEquals(List.of("page", "term"), alpha.inputSchema().get("required"));
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> props = (Map<String, Map<String, Object>>) alpha.inputSchema().get("properties");
        assertEquals(Map.of("minLength", 1, "type", "string"), props.get("term"));
        assertEquals(Map.of("format", "int32", "type", "integer"), props.get("page"));
        assertEquals(Map.of("format", "int32", "maximum", 100, "minimum", 1, "type", "integer"), props.get("limit"));
        assertEquals(Map.of("format", "uuid", "type", List.of("string", "null")), props.get("ownerId"));
        assertEquals(Map.of("items", Map.of("type", "string"), "type", List.of("array", "null")), props.get("tags"));
        assertEquals(
            Map.of(
                "items", Map.of("enum", List.of("EU", "US"), "type", "string"),
                "type", List.of("array", "null"),
                "uniqueItems", true),
            props.get("regions"));

        PipelineReadQueryDescriptor zeta = descriptor.queries().get(1);
        assertEquals(List.of("GET"), zeta.methods());
        assertEquals(
            Map.of("additionalProperties", false, "properties", Map.of(), "type", "object"),
            zeta.inputSchema());
        assertEquals("", zeta.summary());
        assertEquals("", zeta.description());
        String rawJson = Files.readString(result.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH));
        var tree = PipelineJson.mapper().readTree(rawJson);
        assertFalse(tree.path("queries").get(1).has("summary"));
        assertFalse(tree.path("queries").get(1).has("description"));
    }

    @Test
    void mergesMatchingGetAndPostOnSameQueryIdAndRejectsConflictingSchemas() throws Exception {
        String matchingSource = """
            package com.example.read;

            import jakarta.validation.constraints.NotNull;
            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.POST;
            import jakarta.ws.rs.Path;
            import jakarta.ws.rs.QueryParam;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries/dual-lookup")
            public class DualLookupResource {

                public record LookupInput(@NotNull String code, Integer limit) {}
                public record LookupOutput(@NotNull String label) {}

                @GET
                @ReadQuery(value = "dual-lookup", summary = "Lookup by code")
                public LookupOutput getLookup(
                    @QueryParam("code") @NotNull String code,
                    @QueryParam("limit") Integer limit
                ) {
                    return null;
                }

                @POST
                @ReadQuery("dual-lookup")
                public LookupOutput postLookup(LookupInput body) {
                    return null;
                }
            }
            """;

        CompilationResult ok = compile("dual-ok", Map.of("com/example/read/DualLookupResource.java", matchingSource));
        assertTrue(ok.success(), ok.diagnosticsSummary());
        PipelineReadQueriesDescriptor descriptor = parseDescriptor(ok);
        assertEquals(1, descriptor.queries().size());
        assertEquals(List.of("GET", "POST"), descriptor.queries().getFirst().methods());
        assertEquals("Lookup by code", descriptor.queries().getFirst().summary());

        String conflictingSource = """
            package com.example.read;

            import jakarta.validation.constraints.NotNull;
            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.POST;
            import jakarta.ws.rs.Path;
            import jakarta.ws.rs.QueryParam;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries/dual-conflict")
            public class DualConflictResource {

                public record LookupInput(@NotNull String code, String extraField) {}
                public record LookupOutput(@NotNull String label) {}

                @GET
                @ReadQuery("dual-conflict")
                public LookupOutput getLookup(@QueryParam("code") @NotNull String code) {
                    return null;
                }

                @POST
                @ReadQuery("dual-conflict")
                public LookupOutput postLookup(LookupInput body) {
                    return null;
                }
            }
            """;

        CompilationResult conflict = compile("dual-conflict",
            Map.of("com/example/read/DualConflictResource.java", conflictingSource));
        assertFalse(conflict.success(), "Conflicting GET/POST schemas must fail compilation");
        assertTrue(conflict.diagnosticsSummary().contains("conflicting inputSchema"), conflict.diagnosticsSummary());
        assertFalse(Files.exists(conflict.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH)));
    }

    @Test
    void handlesRecursiveSelfReferentialRecordUsingDefsAndRef() throws Exception {
        String source = """
            package com.example.read;

            import java.util.List;
            import jakarta.validation.constraints.NotNull;
            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.Path;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries")
            public class CategoryTreeResource {

                public record CategoryNode(
                    @NotNull String name,
                    CategoryNode parent,
                    List<CategoryNode> children
                ) {}

                @GET
                @Path("/category-tree")
                @ReadQuery("category-tree")
                public CategoryNode tree() {
                    return null;
                }
            }
            """;

        CompilationResult result = compile("recursive", Map.of("com/example/read/CategoryTreeResource.java", source));
        assertTrue(result.success(), result.diagnosticsSummary());

        PipelineReadQueriesDescriptor descriptor = parseDescriptor(result);
        Map<String, Object> out = descriptor.queries().getFirst().outputSchema();
        assertEquals("#/$defs/CategoryNode", out.get("$ref"));
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> defs = (Map<String, Map<String, Object>>) out.get("$defs");
        assertNotNull(defs);
        Map<String, Object> nodeDef = defs.get("CategoryNode");
        assertNotNull(nodeDef);
        assertEquals("object", nodeDef.get("type"));
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> props = (Map<String, Map<String, Object>>) nodeDef.get("properties");
        assertEquals(
            Map.of("anyOf", List.of(Map.of("$ref", "#/$defs/CategoryNode"), Map.of("type", "null"))),
            props.get("parent"));
        assertEquals(
            Map.of("items", Map.of("$ref", "#/$defs/CategoryNode"), "type", List.of("array", "null")),
            props.get("children"));
    }

    @Test
    void supportsExplicitOutputOverrideForJaxRsResponseAndInputOverrideForGet() throws Exception {
        String source = """
            package com.example.read;

            import jakarta.validation.constraints.NotNull;
            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.Path;
            import jakarta.ws.rs.core.Response;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries")
            public class OverrideResource {

                public record FlatFilter(@NotNull String region) {}
                public record ReportPayload(@NotNull String title, int count) {}

                @GET
                @Path("/region-report")
                @ReadQuery(value = "region-report", input = FlatFilter.class, output = ReportPayload.class)
                public Response report() {
                    return null;
                }
            }
            """;

        CompilationResult result = compile("override-ok", Map.of("com/example/read/OverrideResource.java", source));
        assertTrue(result.success(), result.diagnosticsSummary());
        PipelineReadQueriesDescriptor descriptor = parseDescriptor(result);
        PipelineReadQueryDescriptor query = descriptor.queries().getFirst();
        assertEquals(List.of("region"), query.inputSchema().get("required"));
        assertEquals(List.of("count", "title"), query.outputSchema().get("required"));

        String nestedGetOverride = """
            package com.example.read;

            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.Path;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries/bad-get-override")
            public class BadGetOverrideResource {
                public record Inner(String code) {}
                public record NestedFilter(Inner inner) {}

                @GET
                @ReadQuery(value = "bad-get-override", input = NestedFilter.class)
                public String run() {
                    return null;
                }
            }
            """;
        CompilationResult badGet = compile("override-bad-get",
            Map.of("com/example/read/BadGetOverrideResource.java", nestedGetOverride));
        assertFalse(badGet.success(), "Nested object in GET input override must fail compilation");
        assertFalse(Files.exists(badGet.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH)));
    }

    @Test
    void rejectsInvalidQueryIdsPathsVerbsParamsDuplicatesAndUntypedSchemas() throws Exception {
        Map<String, String> negativeCases = new LinkedHashMap<>();
        negativeCases.put("id-uppercase", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/BadId")
            public class R { @GET @ReadQuery("BadId") public String q() { return null; } }
            """);
        negativeCases.put("id-too-short", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/a")
            public class R { @GET @ReadQuery("a") public String q() { return null; } }
            """);
        negativeCases.put("id-leading-digit", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/1bad")
            public class R { @GET @ReadQuery("1bad") public String q() { return null; } }
            """);
        negativeCases.put("id-underscore", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/bad_id")
            public class R { @GET @ReadQuery("bad_id") public String q() { return null; } }
            """);
        String longId = "a" + "b".repeat(64);
        negativeCases.put("id-too-long", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/%s")
            public class R { @GET @ReadQuery("%s") public String q() { return null; } }
            """.formatted(longId, longId));
        negativeCases.put("path-wrong-prefix", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/api/queries/foo-bar")
            public class R { @GET @ReadQuery("foo-bar") public String q() { return null; } }
            """);
        negativeCases.put("path-template", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/{id}")
            public class R { @GET @ReadQuery("foo-bar") public String q() { return null; } }
            """);
        negativeCases.put("path-mismatch", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/mismatch")
            public class R { @GET @ReadQuery("foo-bar") public String q() { return null; } }
            """);
        negativeCases.put("verb-put", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R { @PUT @ReadQuery("foo-bar") public String q() { return null; } }
            """);
        negativeCases.put("verb-patch", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R { @PATCH @ReadQuery("foo-bar") public String q() { return null; } }
            """);
        negativeCases.put("verb-delete", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R { @DELETE @ReadQuery("foo-bar") public String q() { return null; } }
            """);
        negativeCases.put("verb-missing", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R { @ReadQuery("foo-bar") public String q() { return null; } }
            """);
        negativeCases.put("get-with-body", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R {
                public record Body(String a) {}
                @GET @ReadQuery("foo-bar") public String q(Body body) { return null; }
            }
            """);
        negativeCases.put("post-with-body-and-query-param", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R {
                public record Body(String a) {}
                @POST @ReadQuery("foo-bar") public String q(Body body, @QueryParam("page") int page) { return null; }
            }
            """);
        negativeCases.put("get-with-nested-query-param", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R {
                public record Nested(String a) {}
                @GET @ReadQuery("foo-bar") public String q(@QueryParam("n") Nested n) { return null; }
            }
            """);
        negativeCases.put("duplicate-query-post", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/dup-post")
            public class R {
                @POST @ReadQuery("dup-post") public String q1() { return null; }
                @POST @ReadQuery("dup-post") public String q2() { return null; }
            }
            """);
        negativeCases.put("untyped-response-return", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import jakarta.ws.rs.core.Response;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R { @GET @ReadQuery("foo-bar") public Response q() { return null; } }
            """);
        negativeCases.put("untyped-object-return", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R { @GET @ReadQuery("foo-bar") public Object q() { return null; } }
            """);
        negativeCases.put("non-string-map-key", """
            package com.example.neg;
            import java.util.Map;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R { @GET @ReadQuery("foo-bar") public Map<Integer, String> q() { return null; } }
            """);
        negativeCases.put("forbidden-path-param", """
            package com.example.neg;
            import jakarta.ws.rs.*;
            import org.pipelineframework.annotation.ReadQuery;
            @Path("/app/queries/foo-bar")
            public class R { @GET @ReadQuery("foo-bar") public String q(@PathParam("id") String id) { return null; } }
            """);

        for (Map.Entry<String, String> entry : negativeCases.entrySet()) {
            CompilationResult res = compile("neg-" + entry.getKey(), Map.of("com/example/neg/R.java", entry.getValue()));
            assertFalse(res.success(), "Expected compile failure for case '" + entry.getKey() + "'");
            assertFalse(
                Files.exists(res.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH)),
                "read-queries.json must NOT be emitted on failure for case '" + entry.getKey() + "'");
        }
    }

    @Test
    void emitsNoReadQueriesDescriptorWhenNoReadQueryAnnotationExists() throws Exception {
        String plainResource = """
            package com.example.plain;

            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.Path;

            @Path("/app/queries/not-annotated")
            public class PlainResource {
                @GET
                public String ping() {
                    return "ok";
                }
            }
            """;

        CompilationResult res = compile("no-read-queries", Map.of("com/example/plain/PlainResource.java", plainResource));
        assertTrue(res.success(), res.diagnosticsSummary());
        assertFalse(Files.exists(res.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH)));
    }

    @Test
    void defersAndEmitsDescriptorWhenReadQueryReferencesRoundOneGeneratedRecord() throws Exception {
        String resourceSource = """
            package com.example.read;

            import com.example.generated.GeneratedOrderFilter;
            import com.example.generated.GeneratedOrderSummary;
            import io.smallrye.mutiny.Uni;
            import jakarta.validation.constraints.NotNull;
            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.POST;
            import jakarta.ws.rs.Path;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries")
            public class GeneratedDomainQueryResource {

                public record AuthoredHealth(@NotNull String status) {}

                @GET
                @Path("/authored-health")
                @ReadQuery("authored-health")
                public AuthoredHealth health() {
                    return null;
                }

                @POST
                @Path("/generated-orders")
                @ReadQuery(value = "generated-orders", summary = "Orders backed by generated records")
                public Uni<GeneratedOrderSummary> findGeneratedOrders(GeneratedOrderFilter filter) {
                    return null;
                }
            }
            """;

        CompilationResult first = compile(
            "deferred-gen-first",
            Map.of("com/example/read/GeneratedDomainQueryResource.java", resourceSource),
            List.of(new PipelineStepProcessor(), new RoundOneRecordGeneratorProcessor()));
        assertTrue(first.success(), first.diagnosticsSummary());

        Path descriptorPath = first.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH);
        assertTrue(Files.exists(descriptorPath), "read-queries.json must be emitted in Round 2");
        PipelineReadQueriesDescriptor parsed = parseDescriptor(first);
        assertEquals(
            List.of("authored-health", "generated-orders"),
            parsed.queries().stream().map(PipelineReadQueryDescriptor::queryId).toList());

        PipelineReadQueryDescriptor generatedQuery = parsed.queries().get(1);
        assertEquals(List.of("POST"), generatedQuery.methods());
        assertEquals("Orders backed by generated records", generatedQuery.summary());
        assertEquals(List.of("customerCode", "limit"), generatedQuery.inputSchema().get("required"));
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> inProps =
            (Map<String, Map<String, Object>>) generatedQuery.inputSchema().get("properties");
        assertEquals(Map.of("type", "string"), inProps.get("customerCode"));
        assertEquals(Map.of("format", "int32", "type", "integer"), inProps.get("limit"));

        assertEquals(List.of("orderId", "totalCents"), generatedQuery.outputSchema().get("required"));
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> outProps =
            (Map<String, Map<String, Object>>) generatedQuery.outputSchema().get("properties");
        assertEquals(Map.of("format", "uuid", "type", "string"), outProps.get("orderId"));
        assertEquals(Map.of("format", "int64", "type", "integer"), outProps.get("totalCents"));
        assertEquals(Map.of("type", List.of("string", "null")), outProps.get("currency"));

        CompilationResult second = compile(
            "deferred-gen-second",
            Map.of("com/example/read/GeneratedDomainQueryResource.java", resourceSource),
            List.of(new PipelineStepProcessor(), new RoundOneRecordGeneratorProcessor()));
        assertTrue(second.success(), second.diagnosticsSummary());
        assertArrayEquals(
            Files.readAllBytes(descriptorPath),
            Files.readAllBytes(second.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH)));
    }

    @Test
    void failsCompilationWhenReadQueryReferencesNonExistentType() throws Exception {
        String missingTypeSource = """
            package com.example.read;

            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.Path;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries/missing-view")
            public class MissingTypeQueryResource {

                @GET
                @ReadQuery("missing-view")
                public NonExistentOrderView load() {
                    return null;
                }
            }
            """;

        CompilationResult res = compile(
            "missing-type",
            Map.of("com/example/read/MissingTypeQueryResource.java", missingTypeSource));
        assertFalse(res.success(), "Non-existent referenced type must fail compilation");
        assertTrue(res.diagnosticsSummary().contains("ERROR:"), res.diagnosticsSummary());
        assertFalse(Files.exists(res.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH)));
    }

    @Test
    void handlesNullableEnumsPojoVisibilityJsonPropertyAccessAndExpandingRecursiveGenerics() throws Exception {
        String source = """
            package com.example.read;

            import com.fasterxml.jackson.annotation.JsonProperty;
            import jakarta.validation.constraints.NotNull;
            import jakarta.ws.rs.POST;
            import jakarta.ws.rs.Path;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries")
            public class HardeningResource {

                public enum Status { OPEN, CLOSED }

                public static class PojoFilter {
                    private int internalCounter;
                    private String visibleViaGetter;
                    public String publicField;
                    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
                    @NotNull
                    public String serverOnlyOnInput;

                    public String getVisibleViaGetter() {
                        return visibleViaGetter;
                    }
                }

                public record HardenedOutput(
                    Status optionalStatus,
                    @NotNull Status requiredStatus,
                    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) @NotNull String writeOnlySecret,
                    @JsonProperty(access = JsonProperty.Access.READ_ONLY) @NotNull String readOnlyValue
                ) {}

                @POST
                @Path("/hardened-query")
                @ReadQuery("hardened-query")
                public HardenedOutput run(PojoFilter filter) {
                    return null;
                }
            }
            """;

        CompilationResult ok = compile("hardened-ok", Map.of("com/example/read/HardeningResource.java", source));
        assertTrue(ok.success(), ok.diagnosticsSummary());
        PipelineReadQueriesDescriptor descriptor = parseDescriptor(ok);
        PipelineReadQueryDescriptor query = descriptor.queries().getFirst();

        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> inProps =
            (Map<String, Map<String, Object>>) query.inputSchema().get("properties");
        assertFalse(inProps.containsKey("internalCounter"), "Private field without getter must be excluded");
        assertFalse(inProps.containsKey("serverOnlyOnInput"), "READ_ONLY property must be excluded from input");
        assertTrue(inProps.containsKey("visibleViaGetter"));
        assertTrue(inProps.containsKey("publicField"));
        assertFalse(query.inputSchema().containsKey("required"));

        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> outProps =
            (Map<String, Map<String, Object>>) query.outputSchema().get("properties");
        assertFalse(outProps.containsKey("writeOnlySecret"), "WRITE_ONLY property must be excluded from output");
        assertTrue(outProps.containsKey("readOnlyValue"));
        assertEquals(List.of("readOnlyValue", "requiredStatus"), query.outputSchema().get("required"));
        assertEquals(List.of("OPEN", "CLOSED"), outProps.get("requiredStatus").get("enum"));
        assertEquals("string", outProps.get("requiredStatus").get("type"));
        List<Object> expectedNullableEnum = new ArrayList<>();
        expectedNullableEnum.add("OPEN");
        expectedNullableEnum.add("CLOSED");
        expectedNullableEnum.add(null);
        assertEquals(expectedNullableEnum, outProps.get("optionalStatus").get("enum"));
        assertEquals(List.of("string", "null"), outProps.get("optionalStatus").get("type"));

        // Expanding recursive generic type must fail cleanly with a diagnostic instead of StackOverflowError.
        String expandingRecursiveSource = """
            package com.example.read;

            import java.util.List;
            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.Path;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries/expanding-node")
            public class ExpandingRecursiveResource {
                public record Node<T>(Node<List<T>> child) {}

                @GET
                @ReadQuery("expanding-node")
                public Node<String> load() {
                    return null;
                }
            }
            """;
        CompilationResult expanding = compile(
            "expanding-recursive",
            Map.of("com/example/read/ExpandingRecursiveResource.java", expandingRecursiveSource));
        assertFalse(expanding.success(), "Expanding recursive generic type must fail cleanly");
        assertTrue(expanding.diagnosticsSummary().contains("maximum schema nesting depth"),
            expanding.diagnosticsSummary());
        assertFalse(Files.exists(expanding.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH)));
    }

    @Test
    void mergesAuthoredAndLaterRoundGeneratedReadQueryEndpointsIntoSingleDescriptor() throws Exception {
        String authoredSource = """
            package com.example.read;

            import jakarta.ws.rs.GET;
            import jakarta.ws.rs.Path;
            import org.pipelineframework.annotation.ReadQuery;

            @Path("/app/queries/authored-query")
            public class AuthoredQueryResource {
                @GET
                @ReadQuery("authored-query")
                public String authored() {
                    return "ok";
                }
            }
            """;

        CompilationResult res = compile(
            "multi-round-endpoints",
            Map.of("com/example/read/AuthoredQueryResource.java", authoredSource),
            List.of(new PipelineStepProcessor(), new RoundOneReadQueryEndpointGeneratorProcessor()));
        assertTrue(res.success(), res.diagnosticsSummary());
        PipelineReadQueriesDescriptor descriptor = parseDescriptor(res);
        assertEquals(
            List.of("authored-query", "generated-endpoint-query"),
            descriptor.queries().stream().map(PipelineReadQueryDescriptor::queryId).toList());
    }

    @SupportedAnnotationTypes("*")
    @SupportedSourceVersion(SourceVersion.RELEASE_21)
    private static final class RoundOneReadQueryEndpointGeneratorProcessor extends AbstractProcessor {
        private boolean generated;

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
            if (generated || roundEnv.processingOver()) {
                return false;
            }
            generated = true;
            try (var writer = processingEnv.getFiler()
                .createSourceFile("com.example.generated.GeneratedReadQueryResource").openWriter()) {
                writer.write("""
                    package com.example.generated;

                    import jakarta.ws.rs.GET;
                    import jakarta.ws.rs.Path;
                    import org.pipelineframework.annotation.ReadQuery;

                    @Path("/app/queries/generated-endpoint-query")
                    public class GeneratedReadQueryResource {
                        @GET
                        @ReadQuery("generated-endpoint-query")
                        public String generated() {
                            return "ok";
                        }
                    }
                    """);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return false;
        }
    }

    @SupportedAnnotationTypes("*")
    @SupportedSourceVersion(SourceVersion.RELEASE_21)
    private static final class RoundOneRecordGeneratorProcessor extends AbstractProcessor {
        private boolean generated;

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
            if (generated || roundEnv.processingOver()) {
                return false;
            }
            generated = true;
            try {
                try (var writer = processingEnv.getFiler()
                    .createSourceFile("com.example.generated.GeneratedOrderFilter").openWriter()) {
                    writer.write("""
                        package com.example.generated;

                        import jakarta.validation.constraints.NotNull;

                        public record GeneratedOrderFilter(
                            @NotNull String customerCode,
                            int limit
                        ) {}
                        """);
                }
                try (var writer = processingEnv.getFiler()
                    .createSourceFile("com.example.generated.GeneratedOrderSummary").openWriter()) {
                    writer.write("""
                        package com.example.generated;

                        import java.util.UUID;
                        import jakarta.validation.constraints.NotNull;

                        public record GeneratedOrderSummary(
                            @NotNull UUID orderId,
                            long totalCents,
                            String currency
                        ) {}
                        """);
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return false;
        }
    }

    private PipelineReadQueriesDescriptor parseDescriptor(CompilationResult result) throws Exception {
        Path path = result.classOutput().resolve(PipelineReadQueriesDescriptor.RESOURCE_PATH);
        assertTrue(Files.exists(path), "Expected " + PipelineReadQueriesDescriptor.RESOURCE_PATH + " to exist");
        return PipelineJson.mapper().readValue(Files.readAllBytes(path), PipelineReadQueriesDescriptor.class);
    }

    private CompilationResult compile(String caseName, Map<String, String> userSources) throws IOException {
        return compile(caseName, userSources, List.of(new PipelineStepProcessor()));
    }

    private CompilationResult compile(
        String caseName,
        Map<String, String> userSources,
        List<Processor> processors
    ) throws IOException {
        Path caseDir = Files.createDirectories(tempDir.resolve(caseName));
        Path srcDir = Files.createDirectories(caseDir.resolve("src"));
        Path classOut = Files.createDirectories(caseDir.resolve("classes"));
        Path genOut = Files.createDirectories(caseDir.resolve("generated"));

        Map<String, String> allSources = new LinkedHashMap<>(stubSources());
        allSources.putAll(userSources);

        List<Path> sourceFiles = new ArrayList<>();
        for (Map.Entry<String, String> entry : allSources.entrySet()) {
            Path file = srcDir.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            sourceFiles.add(file);
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "System JavaCompiler must be available");
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(
            diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            fileManager.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(classOut));
            fileManager.setLocationFromPaths(StandardLocation.SOURCE_OUTPUT, List.of(genOut));

            List<String> options = List.of(
                "--release", "21",
                "-classpath", System.getProperty("java.class.path"),
                "-Apipeline.generatedSourcesDir=" + genOut.toAbsolutePath());

            JavaCompiler.CompilationTask task = compiler.getTask(
                null,
                fileManager,
                diagnostics,
                options,
                null,
                fileManager.getJavaFileObjectsFromPaths(sourceFiles));
            task.setProcessors(processors);
            boolean success = Boolean.TRUE.equals(task.call());
            return new CompilationResult(success, classOut, diagnostics.getDiagnostics());
        }
    }

    private static Map<String, String> stubSources() {
        Map<String, String> stubs = new LinkedHashMap<>();
        stubs.put("jakarta/ws/rs/Path.java", """
            package jakarta.ws.rs;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.TYPE, ElementType.METHOD})
            public @interface Path { String value(); }
            """);
        stubs.put("jakarta/ws/rs/HttpMethod.java", """
            package jakarta.ws.rs;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.ANNOTATION_TYPE)
            public @interface HttpMethod { String value(); }
            """);
        for (String verb : List.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")) {
            stubs.put("jakarta/ws/rs/" + verb + ".java", """
                package jakarta.ws.rs;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.METHOD)
                @HttpMethod("%s")
                public @interface %s {}
                """.formatted(verb, verb));
        }
        for (String param : List.of("QueryParam", "HeaderParam", "PathParam", "FormParam", "CookieParam", "MatrixParam", "DefaultValue")) {
            stubs.put("jakarta/ws/rs/" + param + ".java", """
                package jakarta.ws.rs;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target({ElementType.PARAMETER, ElementType.FIELD, ElementType.METHOD})
                public @interface %s { String value(); }
                """.formatted(param));
        }
        stubs.put("jakarta/ws/rs/BeanParam.java", """
            package jakarta.ws.rs;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.PARAMETER, ElementType.FIELD})
            public @interface BeanParam {}
            """);
        stubs.put("jakarta/ws/rs/core/Context.java", """
            package jakarta.ws.rs.core;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.PARAMETER, ElementType.FIELD})
            public @interface Context {}
            """);
        stubs.put("jakarta/ws/rs/core/Response.java", """
            package jakarta.ws.rs.core;
            public abstract class Response {}
            """);
        stubs.put("io/smallrye/mutiny/Uni.java", """
            package io.smallrye.mutiny;
            public interface Uni<T> {}
            """);
        stubs.put("org/jboss/resteasy/reactive/RestResponse.java", """
            package org.jboss.resteasy.reactive;
            public abstract class RestResponse<T> {}
            """);
        for (String marker : List.of("NotNull", "NotBlank", "NotEmpty")) {
            stubs.put("jakarta/validation/constraints/" + marker + ".java", """
                package jakarta.validation.constraints;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.TYPE_USE})
                public @interface %s {}
                """.formatted(marker));
        }
        stubs.put("jakarta/validation/constraints/Size.java", """
            package jakarta.validation.constraints;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.TYPE_USE})
            public @interface Size { int min() default 0; int max() default Integer.MAX_VALUE; }
            """);
        stubs.put("jakarta/validation/constraints/Min.java", """
            package jakarta.validation.constraints;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.TYPE_USE})
            public @interface Min { long value(); }
            """);
        stubs.put("jakarta/validation/constraints/Max.java", """
            package jakarta.validation.constraints;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.TYPE_USE})
            public @interface Max { long value(); }
            """);
        stubs.put("jakarta/validation/constraints/Pattern.java", """
            package jakarta.validation.constraints;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.TYPE_USE})
            public @interface Pattern { String regexp(); }
            """);
        return stubs;
    }

    private record CompilationResult(
        boolean success,
        Path classOutput,
        List<Diagnostic<? extends JavaFileObject>> diagnostics
    ) {
        String diagnosticsSummary() {
            StringBuilder sb = new StringBuilder();
            for (Diagnostic<? extends JavaFileObject> d : diagnostics) {
                sb.append(d.getKind()).append(": ").append(d.getMessage(Locale.ROOT)).append('\n');
            }
            return sb.toString();
        }
    }
}
