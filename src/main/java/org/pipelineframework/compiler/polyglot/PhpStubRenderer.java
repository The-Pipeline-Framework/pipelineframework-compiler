package org.pipelineframework.compiler.polyglot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.pipelineframework.compiler.polyglot.PolyglotCompiler.CompiledConnectorOperation;
import org.pipelineframework.compiler.polyglot.PolyglotCompiler.CompiledPlan;
import org.pipelineframework.compiler.polyglot.PolyglotCompiler.CompiledStep;
import org.pipelineframework.compiler.polyglot.PolyglotCompiler.StepHost;
import org.pipelineframework.config.template.PipelineFieldNullability;
import org.pipelineframework.config.template.PipelineFieldPresence;
import org.pipelineframework.config.template.PipelineTemplateTypeDefinition;
import org.pipelineframework.config.template.PipelineTemplateTypeModel;
import org.pipelineframework.config.template.PipelineTemplateTypeReference;

/**
 * Renders thin, zero-dependency PHP 8.2+ types ({@code types.php}) and a core-streams + {@code Fiber}
 * HTTP/1.1 Foreign Function &amp; Tier-2 Custom Connector host ({@code host.php}) from a validated
 * canonical v3 {@link CompiledPlan} (ADR-0092).
 */
final class PhpStubRenderer {

    private static final Set<String> PHP_RESERVED_CLASS_NAMES = Set.of(
        "abstract", "and", "array", "as", "bool", "break", "callable", "case", "catch", "class",
        "clone", "const", "continue", "declare", "default", "do", "echo", "else", "elseif",
        "empty", "enddeclare", "endfor", "endforeach", "endif", "endswitch", "endwhile", "enum",
        "eval", "exit", "extends", "false", "final", "finally", "float", "fn", "for", "foreach",
        "function", "global", "goto", "if", "implements", "include", "include_once", "instanceof",
        "insteadof", "int", "interface", "isset", "iterable", "list", "match", "mixed", "namespace",
        "never", "new", "null", "object", "or", "parent", "print", "private", "protected", "public",
        "readonly", "require", "require_once", "return", "self", "static", "string", "switch",
        "throw", "trait", "true", "try", "unset", "use", "var", "void", "while", "xor", "yield"
    );

    private static final Set<String> PHP_GENERATED_SUPPORT_CLASSES = Set.of(
        "host",
        "tpfunset",
        "functioncontext",
        "tpfbusinessrejectionexception",
        "tpftransientexception",
        "functionhandlers",
        "queryconnectorcontext",
        "commanddispatchidentity",
        "commandconnectorcontext",
        "commandreconcilecontext",
        "connectorhandlers",
        "tpfrawnumber",
        "tpfjsonobject",
        "tpfjson"
    );

    private PhpStubRenderer() {
    }

    static Map<String, String> render(CompiledPlan plan) {
        validatePhpIdentifiers(plan);
        String namespace = phpNamespace(plan.pipelineId());
        Map<String, String> files = new LinkedHashMap<>();
        files.put("types.php", renderTypes(plan, namespace));
        files.put("host.php", renderHost(plan, namespace));
        return files;
    }

    private static void validatePhpIdentifiers(CompiledPlan plan) {
        Map<String, String> seenClasses = new LinkedHashMap<>();
        for (PipelineTemplateTypeDefinition def : plan.typeModel().definitions().values()) {
            if (def instanceof PipelineTemplateTypeDefinition.RecordType
                || def instanceof PipelineTemplateTypeDefinition.UnionType) {
                registerPhpClassName(seenClasses, def.name(), "canonical type '" + def.name() + "'");
            }
            if (def instanceof PipelineTemplateTypeDefinition.UnionType union) {
                for (String variantName : union.variants().keySet()) {
                    String variantClass = union.name() + "_" + toPascal(variantName);
                    registerPhpClassName(
                        seenClasses,
                        variantClass,
                        "union variant '" + union.name() + "." + variantName + "'"
                    );
                }
            }
        }

        Map<String, String> seenFnMethods = new LinkedHashMap<>();
        for (CompiledStep step : plan.allForeignSteps()) {
            String method = PolyglotCompiler.toCamelCase(step.authoredName());
            String key = method.toLowerCase(Locale.ROOT);
            String previous = seenFnMethods.putIfAbsent(key, step.stepId() + " -> " + method);
            if (previous != null) {
                throw new IllegalArgumentException(
                    "PHP FunctionHandlers method name collision (case-insensitive): "
                        + previous + " collides with " + step.stepId() + " -> " + method
                );
            }
        }

        Map<String, String> seenConnectorMethods = new LinkedHashMap<>();
        for (CompiledConnectorOperation q : plan.polyglotQueries()) {
            String method = "query" + toPascal(q.operationId());
            registerPhpMethodName(seenConnectorMethods, method, "query '" + q.operationId() + "'");
        }
        for (CompiledConnectorOperation c : plan.polyglotCommands()) {
            String base = toPascal(c.operationId());
            registerPhpMethodName(seenConnectorMethods, "dispatch" + base, "command dispatch '" + c.operationId() + "'");
            if (c.reconciliationSupported()) {
                registerPhpMethodName(seenConnectorMethods, "reconcile" + base, "command reconcile '" + c.operationId() + "'");
            }
        }
    }

    private static void registerPhpClassName(Map<String, String> seen, String className, String source) {
        String key = className.toLowerCase(Locale.ROOT);
        if (PHP_RESERVED_CLASS_NAMES.contains(key)) {
            throw new IllegalArgumentException(
                "PHP target cannot emit " + source + " because '" + className + "' is a reserved PHP keyword"
            );
        }
        if (PHP_GENERATED_SUPPORT_CLASSES.contains(key)) {
            throw new IllegalArgumentException(
                "PHP target cannot emit " + source + " because '" + className
                    + "' collides case-insensitively with a generated TPF PHP support class"
            );
        }
        String previous = seen.putIfAbsent(key, source + " -> " + className);
        if (previous != null) {
            throw new IllegalArgumentException(
                "PHP class name collision (case-insensitive): " + previous + " collides with " + source + " -> " + className
            );
        }
    }

    private static void registerPhpMethodName(Map<String, String> seen, String methodName, String source) {
        String key = methodName.toLowerCase(Locale.ROOT);
        String previous = seen.putIfAbsent(key, source + " -> " + methodName);
        if (previous != null) {
            throw new IllegalArgumentException(
                "PHP ConnectorHandlers method name collision (case-insensitive): "
                    + previous + " collides with " + source + " -> " + methodName
            );
        }
    }

    static String phpNamespace(String pipelineId) {
        String pascal = toPascal(pipelineId);
        if (pascal.isEmpty() || Character.isDigit(pascal.charAt(0))) {
            pascal = "P" + pascal;
        }
        if (PHP_RESERVED_CLASS_NAMES.contains(pascal.toLowerCase(Locale.ROOT))) {
            pascal = pascal + "Pipeline";
        }
        return "Tpf\\" + pascal;
    }

    private static String renderTypes(CompiledPlan plan, String namespace) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?php\n\n");
        sb.append("// Generated by The Pipeline Framework (TPF) PolyglotCompiler — DO NOT EDIT.\n");
        sb.append("// Pipeline: ").append(plan.pipelineId()).append("\n");
        sb.append("// Contract: ").append(plan.contractVersion()).append("\n\n");
        sb.append("declare(strict_types=1);\n\n");
        sb.append("namespace ").append(namespace).append(";\n\n");

        sb.append("/** Sentinel distinguishing an omitted optional canonical field from explicit null (ADR-0016). */\n");
        sb.append("final readonly class TpfUnset\n");
        sb.append("{\n");
        sb.append("    public function __construct()\n");
        sb.append("    {\n");
        sb.append("    }\n");
        sb.append("}\n\n");

        sb.append("final readonly class FunctionContext\n");
        sb.append("{\n");
        sb.append("    public function __construct(\n");
        sb.append("        public string $stepId,\n");
        sb.append("        public int $stepIndex,\n");
        sb.append("        public ?string $versionTag = null,\n");
        sb.append("    ) {\n");
        sb.append("    }\n");
        sb.append("}\n\n");

        sb.append("final class TpfBusinessRejectionException extends \\RuntimeException\n");
        sb.append("{\n");
        sb.append("    public const DISPOSITION = 'BUSINESS_REJECTION';\n\n");
        sb.append("    public function __construct(\n");
        sb.append("        public readonly string $errorCode,\n");
        sb.append("        string $message,\n");
        sb.append("    ) {\n");
        sb.append("        parent::__construct($message);\n");
        sb.append("    }\n");
        sb.append("}\n\n");

        sb.append("final class TpfTransientException extends \\RuntimeException\n");
        sb.append("{\n");
        sb.append("    public const DISPOSITION = 'TRANSIENT';\n\n");
        sb.append("    public function __construct(\n");
        sb.append("        public readonly string $errorCode,\n");
        sb.append("        string $message,\n");
        sb.append("    ) {\n");
        sb.append("        parent::__construct($message);\n");
        sb.append("    }\n");
        sb.append("}\n\n");

        PipelineTemplateTypeModel model = plan.typeModel();
        List<String> sortedNames = model.definitions().keySet().stream().sorted().toList();
        for (String name : sortedNames) {
            renderTypeDefinition(sb, model.definitions().get(name), model);
        }

        List<CompiledStep> foreignSteps = plan.allForeignSteps();
        sb.append("interface FunctionHandlers\n");
        sb.append("{\n");
        for (CompiledStep step : foreignSteps) {
            String method = PolyglotCompiler.toCamelCase(step.authoredName());
            String inType = phpTypeForNamed(step.inputCanonicalTypeId(), model);
            String outType = phpTypeForNamed(step.outputCanonicalTypeId(), model);
            switch (step.cardinality()) {
                case "ONE_TO_ONE" -> sb.append("    public function ").append(method)
                    .append("(").append(inType).append(" $input, FunctionContext $ctx): ")
                    .append(outType).append(";\n");
                case "ONE_TO_MANY" -> {
                    sb.append("    /** @return iterable<").append(outType).append("> */\n");
                    sb.append("    public function ").append(method)
                        .append("(").append(inType).append(" $input, FunctionContext $ctx): iterable;\n");
                }
                case "MANY_TO_ONE" -> {
                    sb.append("    /** @param iterable<").append(inType).append("> $inputs */\n");
                    sb.append("    public function ").append(method)
                        .append("(iterable $inputs, FunctionContext $ctx): ").append(outType).append(";\n");
                }
                case "MANY_TO_MANY" -> {
                    sb.append("    /**\n");
                    sb.append("     * @param iterable<").append(inType).append("> $inputs\n");
                    sb.append("     * @return iterable<").append(outType).append(">\n");
                    sb.append("     */\n");
                    sb.append("    public function ").append(method)
                        .append("(iterable $inputs, FunctionContext $ctx): iterable;\n");
                }
                default -> throw new IllegalStateException("Unsupported cardinality: " + step.cardinality());
            }
        }
        sb.append("}\n");

        if (!plan.polyglotQueries().isEmpty() || !plan.polyglotCommands().isEmpty()) {
            sb.append("\nfinal readonly class QueryConnectorContext\n");
            sb.append("{\n");
            sb.append("    /** @param array<string, string> $secrets */\n");
            sb.append("    public function __construct(\n");
            sb.append("        public string $operation,\n");
            sb.append("        public array $secrets,\n");
            sb.append("        public ?string $scope = null,\n");
            sb.append("    ) {\n");
            sb.append("    }\n");
            sb.append("}\n\n");

            sb.append("final readonly class CommandDispatchIdentity\n");
            sb.append("{\n");
            sb.append("    public function __construct(\n");
            sb.append("        public string $commandId,\n");
            sb.append("        public string $occurrenceId,\n");
            sb.append("        public string $attemptId,\n");
            sb.append("        public string $providerIdempotencyKey,\n");
            sb.append("    ) {\n");
            sb.append("    }\n");
            sb.append("}\n\n");

            sb.append("final readonly class CommandConnectorContext\n");
            sb.append("{\n");
            sb.append("    /** @param array<string, string> $secrets */\n");
            sb.append("    public function __construct(\n");
            sb.append("        public string $operation,\n");
            sb.append("        public CommandDispatchIdentity $dispatchIdentity,\n");
            sb.append("        public array $secrets,\n");
            sb.append("        public ?string $scope = null,\n");
            sb.append("    ) {\n");
            sb.append("    }\n");
            sb.append("}\n\n");

            sb.append("final readonly class CommandReconcileContext\n");
            sb.append("{\n");
            sb.append("    /** @param array<string, string> $secrets */\n");
            sb.append("    public function __construct(\n");
            sb.append("        public string $operation,\n");
            sb.append("        public string $recoveryTargetIdentity,\n");
            sb.append("        public CommandDispatchIdentity $dispatchIdentity,\n");
            sb.append("        public array $secrets,\n");
            sb.append("    ) {\n");
            sb.append("    }\n");
            sb.append("}\n\n");

            sb.append("interface ConnectorHandlers\n");
            sb.append("{\n");
            for (CompiledConnectorOperation q : plan.polyglotQueries()) {
                String method = "query" + toPascal(q.operationId());
                String inType = phpTypeForNamed(q.inputCanonicalTypeId(), model);
                sb.append("    /** @return array<string, mixed> */\n");
                sb.append("    public function ").append(method)
                    .append("(").append(inType).append(" $input, QueryConnectorContext $ctx): array;\n");
            }
            for (CompiledConnectorOperation c : plan.polyglotCommands()) {
                String base = toPascal(c.operationId());
                String inType = phpTypeForNamed(c.inputCanonicalTypeId(), model);
                sb.append("    /** @return array<string, mixed> */\n");
                sb.append("    public function dispatch").append(base)
                    .append("(").append(inType).append(" $input, CommandConnectorContext $ctx): array;\n");
                if (c.reconciliationSupported()) {
                    sb.append("    /** @return array<string, mixed> */\n");
                    sb.append("    public function reconcile").append(base)
                        .append("(CommandReconcileContext $ctx): array;\n");
                }
            }
            sb.append("}\n");
        }
        return sb.toString();
    }

    private static void renderTypeDefinition(
        StringBuilder sb,
        PipelineTemplateTypeDefinition def,
        PipelineTemplateTypeModel model
    ) {
        if (def instanceof PipelineTemplateTypeDefinition.RecordType record) {
            List<PipelineTemplateTypeDefinition.Field> requiredFields = new ArrayList<>();
            List<PipelineTemplateTypeDefinition.Field> optionalFields = new ArrayList<>();
            record.fields().stream()
                .sorted(Comparator.comparing(PipelineTemplateTypeDefinition.Field::name))
                .forEach(field -> {
                    if (!field.repeated() && field.presence() == PipelineFieldPresence.OPTIONAL) {
                        optionalFields.add(field);
                    } else {
                        requiredFields.add(field);
                    }
                });
            sb.append("final readonly class ").append(record.name()).append("\n");
            sb.append("{\n");
            if (requiredFields.isEmpty() && optionalFields.isEmpty()) {
                sb.append("    public function __construct()\n");
                sb.append("    {\n");
                sb.append("    }\n");
                sb.append("}\n\n");
                return;
            }
            List<String> docParams = new ArrayList<>();
            for (var field : requiredFields) {
                if (field.repeated()) {
                    docParams.add("     * @param list<" + phpDocType(field.type(), model) + "> $" + field.name());
                } else if (field.type() instanceof PipelineTemplateTypeReference.MapType map) {
                    docParams.add("     * @param array<string, " + phpDocType(map.valueType(), model) + "> $" + field.name());
                }
            }
            for (var field : optionalFields) {
                if (field.type() instanceof PipelineTemplateTypeReference.MapType map) {
                    docParams.add("     * @param array<string, " + phpDocType(map.valueType(), model) + ">|TpfUnset $" + field.name());
                }
            }
            if (!docParams.isEmpty()) {
                sb.append("    /**\n");
                for (String doc : docParams) {
                    sb.append(doc).append("\n");
                }
                sb.append("     */\n");
            }
            sb.append("    public function __construct(\n");
            for (var field : requiredFields) {
                if (field.repeated()) {
                    sb.append("        public array $").append(field.name()).append(",\n");
                } else {
                    String typeExpr = phpType(field.type(), model);
                    String nul = field.nullability() == PipelineFieldNullability.NULLABLE ? "|null" : "";
                    sb.append("        public ").append(typeExpr).append(nul).append(" $").append(field.name()).append(",\n");
                }
            }
            for (var field : optionalFields) {
                String typeExpr = phpType(field.type(), model);
                String nul = field.nullability() == PipelineFieldNullability.NULLABLE ? "|null" : "";
                sb.append("        public ").append(typeExpr).append(nul).append("|TpfUnset $")
                    .append(field.name()).append(" = new TpfUnset(),\n");
            }
            sb.append("    ) {\n");
            sb.append("    }\n");
            sb.append("}\n\n");
        } else if (def instanceof PipelineTemplateTypeDefinition.WrapperType wrapper) {
            sb.append("// Canonical wrapper ").append(wrapper.name())
                .append(" -> ").append(phpScalar(wrapper.wraps().name()));
            if (!wrapper.constraints().allowedValues().isEmpty()) {
                sb.append(" (allowed: ")
                    .append(sanitizePhpComment(String.valueOf(wrapper.constraints().allowedValues())))
                    .append(")");
            }
            sb.append("\n\n");
        } else if (def instanceof PipelineTemplateTypeDefinition.AliasType alias) {
            sb.append("// Canonical alias ").append(alias.name())
                .append(" -> ").append(phpDocType(alias.target(), model)).append("\n\n");
        } else if (def instanceof PipelineTemplateTypeDefinition.UnionType union) {
            sb.append("interface ").append(union.name()).append("\n");
            sb.append("{\n");
            sb.append("}\n\n");
            List<PipelineTemplateTypeDefinition.Variant> sorted = union.variants().values().stream()
                .sorted(Comparator.comparing(PipelineTemplateTypeDefinition.Variant::discriminator))
                .toList();
            for (var v : sorted) {
                String clsName = union.name() + "_" + toPascal(v.discriminator());
                String payloadType = phpType(v.payload(), model);
                sb.append("final readonly class ").append(clsName).append(" implements ").append(union.name()).append("\n");
                sb.append("{\n");
                sb.append("    public string $discriminator;\n\n");
                sb.append("    public function __construct(\n");
                sb.append("        public ").append(payloadType).append(" $value,\n");
                sb.append("    ) {\n");
                sb.append("        $this->discriminator = '").append(escapePhp(v.discriminator())).append("';\n");
                sb.append("    }\n");
                sb.append("}\n\n");
            }
        }
    }

    private static String phpTypeForNamed(String name, PipelineTemplateTypeModel model) {
        PipelineTemplateTypeDefinition def = model.definitions().get(name);
        if (def instanceof PipelineTemplateTypeDefinition.WrapperType wrapper) {
            return phpScalar(wrapper.wraps().name());
        }
        if (def instanceof PipelineTemplateTypeDefinition.AliasType alias) {
            return phpType(alias.target(), model);
        }
        return name;
    }

    private static String phpType(PipelineTemplateTypeReference ref, PipelineTemplateTypeModel model) {
        if (ref instanceof PipelineTemplateTypeReference.Named named) {
            return phpTypeForNamed(named.name(), model);
        }
        if (ref instanceof PipelineTemplateTypeReference.Scalar scalar) {
            return phpScalar(scalar.name());
        }
        if (ref instanceof PipelineTemplateTypeReference.MapType) {
            return "array";
        }
        throw new IllegalArgumentException("Unsupported canonical type reference: " + ref);
    }

    private static String phpDocType(PipelineTemplateTypeReference ref, PipelineTemplateTypeModel model) {
        if (ref instanceof PipelineTemplateTypeReference.Named named) {
            return phpTypeForNamed(named.name(), model);
        }
        if (ref instanceof PipelineTemplateTypeReference.Scalar scalar) {
            return phpScalar(scalar.name());
        }
        if (ref instanceof PipelineTemplateTypeReference.MapType map) {
            return "array<string, " + phpDocType(map.valueType(), model) + ">";
        }
        throw new IllegalArgumentException("Unsupported canonical type reference: " + ref);
    }

    private static String phpScalar(String name) {
        return switch (name) {
            case "bool" -> "bool";
            case "int32", "int64" -> "int";
            case "float32", "float64" -> "float";
            case "payload_ref" -> "array";
            default -> "string"; // string, decimal (exact decimal string), uuid, timestamp, date, duration
        };
    }

    private static String renderHost(CompiledPlan plan, String namespace) {
        boolean hasConnectors = !plan.polyglotQueries().isEmpty() || !plan.polyglotCommands().isEmpty();
        StringBuilder sb = new StringBuilder();
        sb.append("<?php\n\n");
        sb.append("// Generated by The Pipeline Framework (TPF) PolyglotCompiler — DO NOT EDIT.\n");
        sb.append("// Thin zero-dependency PHP 8.2+ Foreign Function & Tier-2 Custom Connector Host (ADR-0092).\n\n");
        sb.append("declare(strict_types=1);\n\n");
        sb.append("namespace ").append(namespace).append(";\n\n");
        sb.append("require_once __DIR__ . '/types.php';\n\n");

        sb.append("/** Preserves exact RFC-8259 numeric literals (int64 / arbitrary-precision decimal) without float64 loss. */\n");
        sb.append("final readonly class TpfRawNumber\n");
        sb.append("{\n");
        sb.append("    public function __construct(public string $raw)\n");
        sb.append("    {\n");
        sb.append("    }\n");
        sb.append("}\n\n");

        sb.append("/** Preserves JSON object identity so empty {} never serialises as []. */\n");
        sb.append("final readonly class TpfJsonObject\n");
        sb.append("{\n");
        sb.append("    /** @param array<string, mixed> $entries */\n");
        sb.append("    public function __construct(public array $entries)\n");
        sb.append("    {\n");
        sb.append("    }\n");
        sb.append("}\n\n");

        sb.append("""
            final class TpfJson
            {
                private const NUMBER_RE = '/^-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$/';

                public static function parseExact(string $json): mixed
                {
                    $pos = 0;
                    $len = strlen($json);
                    $value = self::parseValue($json, $pos, $len);
                    self::skipWs($json, $pos, $len);
                    if ($pos !== $len) {
                        throw new \\InvalidArgumentException('Unexpected trailing characters in JSON');
                    }
                    return $value;
                }

                public static function encodeCanonical(mixed $value): string
                {
                    if ($value === null) {
                        return 'null';
                    }
                    if (is_bool($value)) {
                        return $value ? 'true' : 'false';
                    }
                    if (is_int($value)) {
                        return (string) $value;
                    }
                    if (is_float($value)) {
                        if (!is_finite($value)) {
                            throw new \\InvalidArgumentException('Non-finite float value');
                        }
                        return json_encode($value, JSON_THROW_ON_ERROR);
                    }
                    if (is_string($value)) {
                        return json_encode($value, JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE | JSON_THROW_ON_ERROR);
                    }
                    if ($value instanceof TpfRawNumber) {
                        if (!preg_match(self::NUMBER_RE, $value->raw)) {
                            throw new \\InvalidArgumentException('Invalid canonical numeric token: ' . $value->raw);
                        }
                        return $value->raw;
                    }
                    if ($value instanceof TpfJsonObject) {
                        $parts = [];
                        foreach ($value->entries as $k => $v) {
                            $parts[] = json_encode((string) $k, JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE | JSON_THROW_ON_ERROR)
                                . ':' . self::encodeCanonical($v);
                        }
                        return '{' . implode(',', $parts) . '}';
                    }
                    if (is_array($value)) {
                        if (array_is_list($value)) {
                            $parts = [];
                            foreach ($value as $item) {
                                $parts[] = self::encodeCanonical($item);
                            }
                            return '[' . implode(',', $parts) . ']';
                        }
                        $parts = [];
                        foreach ($value as $k => $v) {
                            $parts[] = json_encode((string) $k, JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE | JSON_THROW_ON_ERROR)
                                . ':' . self::encodeCanonical($v);
                        }
                        return '{' . implode(',', $parts) . '}';
                    }
                    throw new \\InvalidArgumentException('Unsupported value type for canonical JSON encoding: ' . get_debug_type($value));
                }

                private static function skipWs(string $s, int &$pos, int $len): void
                {
                    while ($pos < $len) {
                        $c = $s[$pos];
                        if ($c === ' ' || $c === "\\t" || $c === "\\r" || $c === "\\n") {
                            $pos++;
                        } else {
                            break;
                        }
                    }
                }

                private static function parseValue(string $s, int &$pos, int $len): mixed
                {
                    self::skipWs($s, $pos, $len);
                    if ($pos >= $len) {
                        throw new \\InvalidArgumentException('Unexpected end of JSON input');
                    }
                    $c = $s[$pos];
                    return match ($c) {
                        '{' => self::parseObject($s, $pos, $len),
                        '[' => self::parseArray($s, $pos, $len),
                        '"' => self::parseString($s, $pos, $len),
                        't' => self::parseLiteral($s, $pos, $len, 'true', true),
                        'f' => self::parseLiteral($s, $pos, $len, 'false', false),
                        'n' => self::parseLiteral($s, $pos, $len, 'null', null),
                        default => self::parseNumber($s, $pos, $len),
                    };
                }

                private static function parseObject(string $s, int &$pos, int $len): TpfJsonObject
                {
                    $pos++; // '{'
                    $entries = [];
                    self::skipWs($s, $pos, $len);
                    if ($pos < $len && $s[$pos] === '}') {
                        $pos++;
                        return new TpfJsonObject($entries);
                    }
                    while (true) {
                        self::skipWs($s, $pos, $len);
                        if ($pos >= $len || $s[$pos] !== '"') {
                            throw new \\InvalidArgumentException('Expected JSON object key string');
                        }
                        $key = self::parseString($s, $pos, $len);
                        self::skipWs($s, $pos, $len);
                        if ($pos >= $len || $s[$pos] !== ':') {
                            throw new \\InvalidArgumentException('Expected ":" after object key');
                        }
                        $pos++;
                        $entries[$key] = self::parseValue($s, $pos, $len);
                        self::skipWs($s, $pos, $len);
                        if ($pos < $len && $s[$pos] === ',') {
                            $pos++;
                            continue;
                        }
                        if ($pos < $len && $s[$pos] === '}') {
                            $pos++;
                            return new TpfJsonObject($entries);
                        }
                        throw new \\InvalidArgumentException('Expected "," or "}" in JSON object');
                    }
                }

                /** @return list<mixed> */
                private static function parseArray(string $s, int &$pos, int $len): array
                {
                    $pos++; // '['
                    $items = [];
                    self::skipWs($s, $pos, $len);
                    if ($pos < $len && $s[$pos] === ']') {
                        $pos++;
                        return $items;
                    }
                    while (true) {
                        $items[] = self::parseValue($s, $pos, $len);
                        self::skipWs($s, $pos, $len);
                        if ($pos < $len && $s[$pos] === ',') {
                            $pos++;
                            continue;
                        }
                        if ($pos < $len && $s[$pos] === ']') {
                            $pos++;
                            return $items;
                        }
                        throw new \\InvalidArgumentException('Expected "," or "]" in JSON array');
                    }
                }

                private static function parseString(string $s, int &$pos, int $len): string
                {
                    $start = $pos;
                    $pos++; // opening '"'
                    while ($pos < $len) {
                        $c = $s[$pos];
                        if ($c === '\\\\') {
                            $pos += 2;
                            continue;
                        }
                        if ($c === '"') {
                            $pos++;
                            $decoded = json_decode(substr($s, $start, $pos - $start), true, 2, JSON_THROW_ON_ERROR);
                            if (!is_string($decoded)) {
                                throw new \\InvalidArgumentException('Invalid JSON string literal');
                            }
                            return $decoded;
                        }
                        $pos++;
                    }
                    throw new \\InvalidArgumentException('Unterminated JSON string');
                }

                private static function parseLiteral(string $s, int &$pos, int $len, string $lit, mixed $val): mixed
                {
                    $litLen = strlen($lit);
                    if (substr($s, $pos, $litLen) !== $lit) {
                        throw new \\InvalidArgumentException('Invalid JSON literal');
                    }
                    $pos += $litLen;
                    return $val;
                }

                private static function parseNumber(string $s, int &$pos, int $len): TpfRawNumber
                {
                    $start = $pos;
                    if ($s[$pos] === '-') {
                        $pos++;
                    }
                    while ($pos < $len && str_contains('0123456789.eE+-', $s[$pos])) {
                        $pos++;
                    }
                    $raw = substr($s, $start, $pos - $start);
                    if (!preg_match(self::NUMBER_RE, $raw)) {
                        throw new \\InvalidArgumentException('Invalid JSON number: ' . $raw);
                    }
                    return new TpfRawNumber($raw);
                }
            }

            """);

        // Emit Host class with TYPE_CATALOG, exact codec, HMAC + replay protection, and Fiber HTTP/1.1 server
        sb.append("final class Host\n");
        sb.append("{\n");
        sb.append("    private const STREAMING_BODY_DIGEST_SENTINEL = 'STREAMING-NDJSON-V1';\n");
        sb.append("    private const DECIMAL_RE = '/^-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$/';\n");
        sb.append("    private const INT_RE = '/^-?(?:0|[1-9]\\d*)$/';\n");
        sb.append("    private const INT32_MIN = -2147483648;\n");
        sb.append("    private const INT32_MAX = 2147483647;\n\n");

        sb.append("    /** @var array<string, array<string, mixed>> */\n");
        sb.append("    private const TYPE_CATALOG = [\n");
        PipelineTemplateTypeModel model = plan.typeModel();
        for (String name : model.definitions().keySet().stream().sorted().toList()) {
            sb.append("        '").append(escapePhp(name)).append("' => ")
                .append(renderPhpMetaDef(model.definitions().get(name))).append(",\n");
        }
        sb.append("    ];\n\n");

        sb.append("    /** @var resource */\n");
        sb.append("    private $server;\n");
        sb.append("    private string $baseUrl;\n");
        sb.append("    private bool $stopped = false;\n");
        sb.append("    /** @var array<string, float> */\n");
        sb.append("    private array $seenNonces = [];\n\n");

        sb.append("    private function __construct(\n");
        sb.append("        mixed $server,\n");
        sb.append("        string $baseUrl,\n");
        sb.append("        private readonly FunctionHandlers $handlers,\n");
        if (hasConnectors) {
            sb.append("        private readonly ConnectorHandlers $connectors,\n");
        }
        sb.append("        private readonly string $sharedSecret,\n");
        sb.append("        private readonly float $signatureToleranceSeconds,\n");
        sb.append("        private readonly int $maxBodyBytes,\n");
        sb.append("    ) {\n");
        sb.append("        $this->server = $server;\n");
        sb.append("        $this->baseUrl = $baseUrl;\n");
        sb.append("    }\n\n");

        sb.append("    public static function start(\n");
        sb.append("        FunctionHandlers $handlers,\n");
        if (hasConnectors) {
            sb.append("        ConnectorHandlers $connectors,\n");
        }
        sb.append("        string $sharedSecret,\n");
        sb.append("        string $host = '127.0.0.1',\n");
        sb.append("        int $port = 0,\n");
        sb.append("        float $signatureToleranceSeconds = 120.0,\n");
        sb.append("        int $maxBodyBytes = 4194304,\n");
        sb.append("    ): self {\n");
        sb.append("        if (PHP_INT_SIZE < 8) {\n");
        sb.append("            throw new \\RuntimeException('TPF PHP Foreign Host requires 64-bit PHP for exact int64 fidelity');\n");
        sb.append("        }\n");
        sb.append("        if ($sharedSecret === '') {\n");
        sb.append("            throw new \\InvalidArgumentException('sharedSecret must not be empty');\n");
        sb.append("        }\n");
        sb.append("        $bindAddr = str_contains($host, ':') ? \"tcp://[{$host}]:{$port}\" : \"tcp://{$host}:{$port}\";\n");
        sb.append("        $server = @stream_socket_server($bindAddr, $errno, $errstr);\n");
        sb.append("        if ($server === false) {\n");
        sb.append("            throw new \\RuntimeException(\"Failed to bind {$bindAddr}: ({$errno}) {$errstr}\");\n");
        sb.append("        }\n");
        sb.append("        stream_set_blocking($server, false);\n");
        sb.append("        $bound = stream_socket_get_name($server, false);\n");
        sb.append("        if ($bound === false) {\n");
        sb.append("            fclose($server);\n");
        sb.append("            throw new \\RuntimeException('Failed to determine bound socket address');\n");
        sb.append("        }\n");
        sb.append("        $lastColon = strrpos($bound, ':');\n");
        sb.append("        $boundHost = $lastColon !== false ? substr($bound, 0, $lastColon) : $bound;\n");
        sb.append("        $boundPort = $lastColon !== false ? substr($bound, $lastColon + 1) : '';\n");
        sb.append("        $authority = (str_contains($boundHost, ':') && !str_starts_with($boundHost, '['))\n");
        sb.append("            ? \"[{$boundHost}]:{$boundPort}\"\n");
        sb.append("            : $bound;\n");
        sb.append("        $baseUrl = 'http://' . $authority;\n");
        sb.append("        return new self(\n");
        sb.append("            $server,\n");
        sb.append("            $baseUrl,\n");
        sb.append("            $handlers,\n");
        if (hasConnectors) {
            sb.append("            $connectors,\n");
        }
        sb.append("            $sharedSecret,\n");
        sb.append("            $signatureToleranceSeconds,\n");
        sb.append("            $maxBodyBytes,\n");
        sb.append("        );\n");
        sb.append("    }\n\n");

        sb.append("    public function baseUrl(): string\n");
        sb.append("    {\n");
        sb.append("        return $this->baseUrl;\n");
        sb.append("    }\n\n");

        sb.append("    public function stop(): void\n");
        sb.append("    {\n");
        sb.append("        $this->stopped = true;\n");
        sb.append("    }\n\n");

        sb.append("""
                public function serve(): void
                {
                    if (function_exists('pcntl_signal')) {
                        pcntl_signal(SIGTERM, function (): void { $this->stopped = true; });
                        pcntl_signal(SIGINT, function (): void { $this->stopped = true; });
                    }
                    /** @var array<int, array{fiber: \\Fiber, conn: resource, wait: string}> $tasks */
                    $tasks = [];
                    try {
                        while (!$this->stopped) {
                            if (function_exists('pcntl_signal_dispatch')) {
                                pcntl_signal_dispatch();
                            }
                            $read = [0 => $this->server];
                            $write = [];
                            foreach ($tasks as $id => $task) {
                                if ($task['wait'] === 'read') {
                                    $read[$id] = $task['conn'];
                                } elseif ($task['wait'] === 'write') {
                                    $write[$id] = $task['conn'];
                                }
                            }
                            $except = null;
                            $selected = @stream_select($read, $write, $except, 0, 50_000);
                            if ($selected === false) {
                                continue;
                            }
                            if (in_array($this->server, $read, true)) {
                                while (($conn = @stream_socket_accept($this->server, 0)) !== false) {
                                    stream_set_blocking($conn, false);
                                    $id = (int) $conn;
                                    $fiber = new \\Fiber(function () use ($conn): void {
                                        $this->handleConnection($conn);
                                    });
                                    try {
                                        $signal = $fiber->start();
                                        if ($fiber->isTerminated()) {
                                            @fclose($conn);
                                        } else {
                                            $tasks[$id] = [
                                                'fiber' => $fiber,
                                                'conn' => $conn,
                                                'wait' => is_array($signal) ? ($signal['wait'] ?? 'read') : 'read',
                                            ];
                                        }
                                    } catch (\\Throwable) {
                                        @fclose($conn);
                                    }
                                }
                            }
                            $readyIds = [];
                            foreach ($read as $s) {
                                if ($s !== $this->server) {
                                    $readyIds[(int) $s] = true;
                                }
                            }
                            foreach ($write as $s) {
                                $readyIds[(int) $s] = true;
                            }
                            foreach (array_keys($readyIds) as $id) {
                                if (!isset($tasks[$id])) {
                                    continue;
                                }
                                $task = $tasks[$id];
                                try {
                                    $signal = $task['fiber']->resume();
                                    if ($task['fiber']->isTerminated()) {
                                        @fclose($task['conn']);
                                        unset($tasks[$id]);
                                    } else {
                                        $tasks[$id]['wait'] = is_array($signal) ? ($signal['wait'] ?? 'read') : 'read';
                                    }
                                } catch (\\Throwable) {
                                    @fclose($task['conn']);
                                    unset($tasks[$id]);
                                }
                            }
                        }
                    } finally {
                        foreach ($tasks as $task) {
                            @fclose($task['conn']);
                        }
                        @fclose($this->server);
                    }
                }

                /** @param resource $conn */
                private function handleConnection($conn): void
                {
                    $buf = '';
                    while (!$this->stopped) {
                        $head = $this->readUntil($conn, $buf, "\\r\\n\\r\\n", 65536);
                        if ($head === null) {
                            return;
                        }
                        $lines = explode("\\r\\n", $head);
                        $reqLine = array_shift($lines);
                        if ($reqLine === null || $reqLine === '') {
                            return;
                        }
                        $parts = explode(' ', $reqLine, 3);
                        if (count($parts) < 2) {
                            $this->sendJson($conn, 400, ['status' => 'ERROR', 'code' => 'BAD_REQUEST'], true);
                            return;
                        }
                        $method = strtoupper($parts[0]);
                        $path = explode('?', $parts[1], 2)[0];
                        $headers = [];
                        foreach ($lines as $hdrLine) {
                            $colon = strpos($hdrLine, ':');
                            if ($colon !== false) {
                                $name = strtolower(trim(substr($hdrLine, 0, $colon)));
                                $val = trim(substr($hdrLine, $colon + 1));
                                $headers[$name] = isset($headers[$name]) ? $headers[$name] . ', ' . $val : $val;
                            }
                        }
                        $closeAfter = strtolower($headers['connection'] ?? '') === 'close';
                        $keepOpen = $this->dispatch($conn, $buf, $method, $path, $headers, $closeAfter);
                        if (!$keepOpen || $closeAfter) {
                            return;
                        }
                    }
                }

                /** @param resource $conn */
                private function readMore($conn, string &$buf): bool
                {
                    while (true) {
                        $chunk = @fread($conn, 8192);
                        if ($chunk === false) {
                            return false;
                        }
                        if ($chunk !== '') {
                            $buf .= $chunk;
                            return true;
                        }
                        if (@feof($conn)) {
                            return false;
                        }
                        \\Fiber::suspend(['wait' => 'read', 'stream' => $conn]);
                    }
                }

                /** @param resource $conn */
                private function readUntil($conn, string &$buf, string $delim, int $maxBytes): ?string
                {
                    while (true) {
                        $idx = strpos($buf, $delim);
                        if ($idx !== false) {
                            if ($idx > $maxBytes) {
                                throw new \\LengthException('Header or line exceeded maximum bytes');
                            }
                            $out = substr($buf, 0, $idx);
                            $buf = substr($buf, $idx + strlen($delim));
                            return $out;
                        }
                        if (strlen($buf) > $maxBytes) {
                            throw new \\LengthException('Header or line exceeded maximum bytes');
                        }
                        if (!$this->readMore($conn, $buf)) {
                            return null;
                        }
                    }
                }

                /** @param resource $conn */
                private function readExact($conn, string &$buf, int $count): ?string
                {
                    while (strlen($buf) < $count) {
                        if (!$this->readMore($conn, $buf)) {
                            return null;
                        }
                    }
                    $out = substr($buf, 0, $count);
                    $buf = substr($buf, $count);
                    return $out;
                }

                /**
                 * @param resource $conn
                 * @param array<string, string> $headers
                 */
                private function readBody($conn, string &$buf, array $headers): string
                {
                    $te = strtolower($headers['transfer-encoding'] ?? '');
                    if (str_contains($te, 'chunked')) {
                        $body = '';
                        while (true) {
                            $sizeLine = $this->readUntil($conn, $buf, "\\r\\n", 1024);
                            if ($sizeLine === null) {
                                throw new \\RuntimeException('Unexpected EOF before chunked body terminator');
                            }
                            $size = (int) hexdec(trim(explode(';', $sizeLine, 2)[0]));
                            if ($size === 0) {
                                // Drain optional trailers until empty CRLF
                                while (true) {
                                    $trailer = $this->readUntil($conn, $buf, "\\r\\n", 4096);
                                    if ($trailer === null) {
                                        throw new \\RuntimeException('Unexpected EOF before chunked trailer terminator');
                                    }
                                    if ($trailer === '') {
                                        break;
                                    }
                                }
                                break;
                            }
                            if (strlen($body) + $size > $this->maxBodyBytes) {
                                throw new \\LengthException('Request body exceeds maxBodyBytes');
                            }
                            $chunk = $this->readExact($conn, $buf, $size);
                            if ($chunk === null) {
                                throw new \\RuntimeException('Unexpected EOF inside chunked body');
                            }
                            $body .= $chunk;
                            if ($this->readExact($conn, $buf, 2) === null) {
                                throw new \\RuntimeException('Unexpected EOF before chunk CRLF');
                            }
                        }
                        return $body;
                    }
                    $length = (int) ($headers['content-length'] ?? '0');
                    if ($length < 0 || $length > $this->maxBodyBytes) {
                        throw new \\LengthException('Request body exceeds maxBodyBytes');
                    }
                    if ($length === 0) {
                        return '';
                    }
                    $body = $this->readExact($conn, $buf, $length);
                    if ($body === null) {
                        throw new \\RuntimeException('Unexpected EOF while reading request body');
                    }
                    return $body;
                }

                /**
                 * Lazily yields NDJSON lines from either chunked or content-length HTTP/1.1 request bodies,
                 * suspending the active Fiber between chunks so MANY_TO_MANY duplex streams interleave live.
                 *
                 * @param resource $conn
                 * @param array<string, string> $headers
                 * @return \\Generator<int, string, void, void>
                 */
                private function iterNdjsonLines($conn, string &$buf, array $headers): \\Generator
                {
                    $te = strtolower($headers['transfer-encoding'] ?? '');
                    if (str_contains($te, 'chunked')) {
                        $lineBuf = '';
                        while (true) {
                            $sizeLine = $this->readUntil($conn, $buf, "\\r\\n", 1024);
                            if ($sizeLine === null) {
                                break;
                            }
                            $size = (int) hexdec(trim(explode(';', $sizeLine, 2)[0]));
                            if ($size === 0) {
                                while (true) {
                                    $trailer = $this->readUntil($conn, $buf, "\\r\\n", 4096);
                                    if ($trailer === null || $trailer === '') {
                                        break;
                                    }
                                }
                                break;
                            }
                            $remaining = $size;
                            while ($remaining > 0) {
                                if ($buf === '' && !$this->readMore($conn, $buf)) {
                                    break 2;
                                }
                                $take = min($remaining, strlen($buf));
                                $lineBuf .= substr($buf, 0, $take);
                                $buf = substr($buf, $take);
                                $remaining -= $take;
                                while (($nl = strpos($lineBuf, "\\n")) !== false) {
                                    if ($nl > $this->maxBodyBytes) {
                                        throw new \\LengthException('NDJSON frame exceeds maxBodyBytes');
                                    }
                                    $line = rtrim(substr($lineBuf, 0, $nl), "\\r");
                                    $lineBuf = substr($lineBuf, $nl + 1);
                                    yield $line;
                                }
                                if (strlen($lineBuf) > $this->maxBodyBytes) {
                                    throw new \\LengthException('NDJSON frame exceeds maxBodyBytes');
                                }
                            }
                            $this->readExact($conn, $buf, 2); // chunk trailing CRLF
                        }
                        if (strlen($lineBuf) > $this->maxBodyBytes) {
                            throw new \\LengthException('NDJSON frame exceeds maxBodyBytes');
                        }
                        if (trim($lineBuf) !== '') {
                            yield rtrim($lineBuf, "\\r");
                        }
                        return;
                    }
                    $remaining = (int) ($headers['content-length'] ?? '0');
                    $lineBuf = '';
                    while ($remaining > 0) {
                        if ($buf === '' && !$this->readMore($conn, $buf)) {
                            break;
                        }
                        $take = min($remaining, strlen($buf));
                        $lineBuf .= substr($buf, 0, $take);
                        $buf = substr($buf, $take);
                        $remaining -= $take;
                        while (($nl = strpos($lineBuf, "\\n")) !== false) {
                            if ($nl > $this->maxBodyBytes) {
                                throw new \\LengthException('NDJSON frame exceeds maxBodyBytes');
                            }
                            $line = rtrim(substr($lineBuf, 0, $nl), "\\r");
                            $lineBuf = substr($lineBuf, $nl + 1);
                            yield $line;
                        }
                        if (strlen($lineBuf) > $this->maxBodyBytes) {
                            throw new \\LengthException('NDJSON frame exceeds maxBodyBytes');
                        }
                    }
                    if (strlen($lineBuf) > $this->maxBodyBytes) {
                        throw new \\LengthException('NDJSON frame exceeds maxBodyBytes');
                    }
                    if (trim($lineBuf) !== '') {
                        yield rtrim($lineBuf, "\\r");
                    }
                }

                /** @param resource $conn */
                private function writeAll($conn, string $data): void
                {
                    $offset = 0;
                    $len = strlen($data);
                    $zeroWrites = 0;
                    while ($offset < $len) {
                        $written = @fwrite($conn, substr($data, $offset));
                        if ($written === false) {
                            throw new \\RuntimeException('Socket write failed');
                        }
                        if ($written === 0) {
                            if (@feof($conn) || $zeroWrites >= 3) {
                                throw new \\RuntimeException('Socket closed during write');
                            }
                            \\Fiber::suspend(['wait' => 'write', 'stream' => $conn]);
                            $zeroWrites++;
                            continue;
                        }
                        $zeroWrites = 0;
                        $offset += $written;
                    }
                }

                /** @param resource $conn */
                private function sendJson($conn, int $status, mixed $obj, bool $close): void
                {
                    $this->sendPreparedJson($conn, $status, TpfJson::encodeCanonical($obj), $close);
                }

                /** @param resource $conn */
                private function sendPreparedJson($conn, int $status, string $payload, bool $close): void
                {
                    $reason = match ($status) {
                        200 => 'OK',
                        400 => 'Bad Request',
                        401 => 'Unauthorized',
                        404 => 'Not Found',
                        405 => 'Method Not Allowed',
                        413 => 'Payload Too Large',
                        default => 'Error',
                    };
                    $connHdr = $close ? 'close' : 'keep-alive';
                    $resp = "HTTP/1.1 {$status} {$reason}\\r\\n"
                        . "Content-Type: application/json\\r\\n"
                        . 'Content-Length: ' . strlen($payload) . "\\r\\n"
                        . "Connection: {$connHdr}\\r\\n\\r\\n"
                        . $payload;
                    $this->writeAll($conn, $resp);
                }

                /** @param resource $conn */
                private function startNdjsonResponse($conn): void
                {
                    $hdrs = "HTTP/1.1 200 OK\\r\\n"
                        . "Content-Type: application/x-ndjson\\r\\n"
                        . "Transfer-Encoding: chunked\\r\\n"
                        . "Connection: close\\r\\n\\r\\n";
                    $this->writeAll($conn, $hdrs);
                }

                /** @param resource $conn */
                private function writeNdjsonChunk($conn, mixed $obj): void
                {
                    $line = TpfJson::encodeCanonical($obj) . "\\n";
                    $this->writeAll($conn, dechex(strlen($line)) . "\\r\\n" . $line . "\\r\\n");
                }

                /** @param array<string, string> $headers */
                private function verifyHmac(array $headers, string $method, string $path, string $body): bool
                {
                    $ts = $headers['x-tpf-worker-timestamp'] ?? '';
                    $nonce = $headers['x-tpf-worker-nonce'] ?? '';
                    $sig = $headers['x-tpf-worker-signature'] ?? '';
                    if ($ts === '' || $nonce === '' || $sig === '') {
                        return false;
                    }
                    if (!preg_match('/(?:Z|[+-]\\d{2}:?\\d{2})$/', $ts)) {
                        return false;
                    }
                    try {
                        $parsed = new \\DateTimeImmutable($ts);
                    } catch (\\Throwable) {
                        return false;
                    }
                    $now = microtime(true);
                    $tsFloat = (float) $parsed->format('U.u');
                    if (abs($now - $tsFloat) > $this->signatureToleranceSeconds) {
                        return false;
                    }
                    if (isset($this->seenNonces[$nonce]) && $this->seenNonces[$nonce] >= $now) {
                        return false;
                    }
                    $bodyHash = hash('sha256', $body);
                    $canonical = "{$method}\\n{$path}\\n{$ts}\\n{$nonce}\\n{$bodyHash}";
                    $expected = hash_hmac('sha256', $canonical, $this->sharedSecret);
                    if (!hash_equals($expected, $sig)) {
                        return false;
                    }
                    if (count($this->seenNonces) > 1024) {
                        foreach ($this->seenNonces as $k => $exp) {
                            if ($exp < $now) {
                                unset($this->seenNonces[$k]);
                            }
                        }
                    }
                    $this->seenNonces[$nonce] = $tsFloat + $this->signatureToleranceSeconds;
                    return true;
                }

                /** @return array<string, string> */
                private static function classifyFailure(\\Throwable $err): array
                {
                    $msg = $err->getMessage();
                    if (json_encode($msg) === false) {
                        $msg = 'Non-UTF-8 error message';
                    }
                    if ($err instanceof TpfBusinessRejectionException) {
                        return ['disposition' => 'BUSINESS_REJECTION', 'code' => $err->errorCode, 'message' => $msg];
                    }
                    if ($err instanceof TpfTransientException) {
                        return ['disposition' => 'TRANSIENT', 'code' => $err->errorCode, 'message' => $msg];
                    }
                    return ['disposition' => 'UNCLASSIFIED', 'code' => 'UNCLASSIFIED', 'message' => $msg];
                }

                /** @param array<string, mixed> $meta */
                private static function decodeValue(array $meta, mixed $raw): mixed
                {
                    if ($raw === null) {
                        return null;
                    }
                    return match ($meta['kind']) {
                        'named' => self::decodeNamed((string) $meta['id'], $raw),
                        'alias' => self::decodeValue($meta['target'], $raw),
                        'wrapper' => self::decodeScalar((string) $meta['wraps'], $raw),
                        'scalar' => self::decodeScalar((string) $meta['id'], $raw),
                        'map' => self::decodeMap($meta['value'], $raw),
                        default => self::unwrapRaw($raw),
                    };
                }

                /**
                 * @param array<string, mixed> $valMeta
                 * @return array<string, mixed>
                 */
                private static function decodeMap(array $valMeta, mixed $raw): array
                {
                    $entries = $raw instanceof TpfJsonObject ? $raw->entries : (is_array($raw) ? $raw : []);
                    $out = [];
                    foreach ($entries as $k => $v) {
                        $out[(string) $k] = self::decodeValue($valMeta, $v);
                    }
                    return $out;
                }

                private static function decodeNamed(string $name, mixed $raw): mixed
                {
                    if ($raw === null) {
                        return null;
                    }
                    $meta = self::TYPE_CATALOG[$name];
                    $kind = $meta['kind'];
                    if ($kind === 'record') {
                        $entries = $raw instanceof TpfJsonObject ? $raw->entries : (is_array($raw) ? $raw : []);
                        $args = [];
                        foreach ($meta['fields'] as $fname => $fmeta) {
                            if (!array_key_exists($fname, $entries)) {
                                if ($fmeta['repeated']) {
                                    $args[$fname] = [];
                                }
                                continue;
                            }
                            $val = $entries[$fname];
                            if ($fmeta['repeated']) {
                                $list = [];
                                foreach ($val as $item) {
                                    $list[] = self::decodeValue($fmeta['type'], $item);
                                }
                                $args[$fname] = $list;
                            } else {
                                $args[$fname] = self::decodeValue($fmeta['type'], $val);
                            }
                        }
                        $cls = __NAMESPACE__ . '\\\\' . $name;
                        return new $cls(...$args);
                    }
                    if ($kind === 'union') {
                        $entries = $raw instanceof TpfJsonObject ? $raw->entries : (is_array($raw) ? $raw : []);
                        $disc = (string) $entries['discriminator'];
                        $vmeta = $meta['variants'][$disc];
                        $cls = __NAMESPACE__ . '\\\\' . $vmeta['class'];
                        return new $cls(self::decodeValue($vmeta['payload'], $entries['value']));
                    }
                    return self::decodeValue($meta, $raw);
                }

                private static function decodeScalar(string $scalarId, mixed $raw): mixed
                {
                    if ($scalarId === 'decimal') {
                        $str = $raw instanceof TpfRawNumber ? $raw->raw : (string) $raw;
                        if (!preg_match(self::DECIMAL_RE, $str)) {
                            throw new \\InvalidArgumentException('Invalid canonical decimal: ' . $str);
                        }
                        return $str;
                    }
                    if ($scalarId === 'int32' || $scalarId === 'int64') {
                        if (is_int($raw)) {
                            $parsed = $raw;
                        } else {
                            $str = $raw instanceof TpfRawNumber ? $raw->raw : (string) $raw;
                            if (!preg_match(self::INT_RE, $str)) {
                                throw new \\InvalidArgumentException('Invalid canonical integer: ' . $str);
                            }
                            if ($str === '-9223372036854775808') {
                                $parsed = PHP_INT_MIN;
                            } else {
                                $parsed = filter_var($str, FILTER_VALIDATE_INT);
                                if ($parsed === false) {
                                    throw new \\OverflowException('Integer out of signed 64-bit range: ' . $str);
                                }
                            }
                        }
                        if ($scalarId === 'int32' && ($parsed < self::INT32_MIN || $parsed > self::INT32_MAX)) {
                            throw new \\OverflowException('Integer out of signed 32-bit range: ' . $parsed);
                        }
                        return $parsed;
                    }
                    if ($scalarId === 'float32' || $scalarId === 'float64') {
                        return $raw instanceof TpfRawNumber ? (float) $raw->raw : (float) $raw;
                    }
                    if ($scalarId === 'bool') {
                        return (bool) $raw;
                    }
                    return self::unwrapRaw($raw);
                }

                private static function unwrapRaw(mixed $raw): mixed
                {
                    if ($raw instanceof TpfRawNumber) {
                        if (preg_match(self::INT_RE, $raw->raw)) {
                            if ($raw->raw === '-9223372036854775808') {
                                return PHP_INT_MIN;
                            }
                            $parsed = filter_var($raw->raw, FILTER_VALIDATE_INT);
                            if ($parsed !== false) {
                                return $parsed;
                            }
                        }
                        return (float) $raw->raw;
                    }
                    if ($raw instanceof TpfJsonObject) {
                        $out = [];
                        foreach ($raw->entries as $k => $v) {
                            $out[$k] = self::unwrapRaw($v);
                        }
                        return $out;
                    }
                    if (is_array($raw)) {
                        $out = [];
                        foreach ($raw as $k => $v) {
                            $out[$k] = self::unwrapRaw($v);
                        }
                        return $out;
                    }
                    return $raw;
                }

                /** @param array<string, mixed> $meta */
                private static function encodeValue(array $meta, mixed $value): mixed
                {
                    if ($value === null) {
                        return null;
                    }
                    $kind = $meta['kind'];
                    if ($kind === 'named') {
                        return self::encodeValue(self::TYPE_CATALOG[(string) $meta['id']], $value);
                    }
                    if ($kind === 'alias') {
                        return self::encodeValue($meta['target'], $value);
                    }
                    if ($kind === 'wrapper') {
                        return self::encodeScalar((string) $meta['wraps'], $value);
                    }
                    if ($kind === 'scalar') {
                        return self::encodeScalar((string) $meta['id'], $value);
                    }
                    if ($kind === 'map') {
                        $out = [];
                        foreach ($value as $k => $v) {
                            $out[(string) $k] = self::encodeValue($meta['value'], $v);
                        }
                        return new TpfJsonObject($out);
                    }
                    if ($kind === 'record') {
                        $out = [];
                        foreach ($meta['fields'] as $fname => $fmeta) {
                            if (is_object($value)) {
                                $fval = $value->{$fname};
                            } elseif (is_array($value) && array_key_exists($fname, $value)) {
                                $fval = $value[$fname];
                            } else {
                                $fval = new TpfUnset();
                            }
                            if ($fval instanceof TpfUnset) {
                                continue;
                            }
                            if ($fmeta['repeated']) {
                                $list = [];
                                foreach ($fval as $item) {
                                    $list[] = self::encodeValue($fmeta['type'], $item);
                                }
                                $out[$fname] = $list;
                            } else {
                                $out[$fname] = self::encodeValue($fmeta['type'], $fval);
                            }
                        }
                        return new TpfJsonObject($out);
                    }
                    if ($kind === 'union') {
                        $disc = is_object($value) ? (string) $value->discriminator : (string) $value['discriminator'];
                        $inner = is_object($value) ? $value->value : $value['value'];
                        $vmeta = $meta['variants'][$disc];
                        return new TpfJsonObject([
                            'discriminator' => $disc,
                            'value' => self::encodeValue($vmeta['payload'], $inner),
                        ]);
                    }
                    return $value;
                }

                private static function encodeScalar(string $scalarId, mixed $value): mixed
                {
                    if ($scalarId === 'decimal') {
                        $str = is_object($value) && method_exists($value, '__toString') ? (string) $value : (string) $value;
                        if (!preg_match(self::DECIMAL_RE, $str)) {
                            throw new \\InvalidArgumentException('Invalid canonical decimal value: ' . $str);
                        }
                        return new TpfRawNumber($str);
                    }
                    if ($scalarId === 'int32' || $scalarId === 'int64') {
                        $intVal = (int) $value;
                        if ($scalarId === 'int32' && ($intVal < self::INT32_MIN || $intVal > self::INT32_MAX)) {
                            throw new \\OverflowException('Integer out of signed 32-bit range: ' . $intVal);
                        }
                        return $intVal;
                    }
                    if ($scalarId === 'payload_ref' && is_array($value)) {
                        return new TpfJsonObject($value);
                    }
                    return $value;
                }

                /** @return array<string, mixed> */
                private static function envEntries(mixed $env): array
                {
                    return $env instanceof TpfJsonObject ? $env->entries : (is_array($env) ? $env : []);
                }

                /** @return array<string, string> */
                private static function stringMap(mixed $raw): array
                {
                    $entries = self::envEntries($raw);
                    $out = [];
                    foreach ($entries as $k => $v) {
                        $out[(string) $k] = (string) $v;
                    }
                    return $out;
                }

            """);

        // Emit dispatch() method with routes for health, all foreign functions, and Tier-2 connectors
        sb.append("    /**\n");
        sb.append("     * @param resource $conn\n");
        sb.append("     * @param array<string, string> $headers\n");
        sb.append("     */\n");
        sb.append("    private function dispatch($conn, string &$buf, string $method, string $path, array $headers, bool $closeAfter): bool\n");
        sb.append("    {\n");
        sb.append("        if ($method === 'GET' && $path === '/tpf/health') {\n");
        sb.append("            $this->sendJson($conn, 200, ['status' => 'OK'], $closeAfter);\n");
        sb.append("            return !$closeAfter;\n");
        sb.append("        }\n");
        sb.append("        if ($method !== 'POST') {\n");
        sb.append("            $this->sendJson($conn, 405, ['status' => 'ERROR', 'code' => 'METHOD_NOT_ALLOWED'], true);\n");
        sb.append("            return false;\n");
        sb.append("        }\n\n");

        for (CompiledStep step : plan.allForeignSteps()) {
            String endpoint = step.endpointPath().orElseThrow();
            String method = PolyglotCompiler.toCamelCase(step.authoredName());
            sb.append("        if ($path === '").append(escapePhp(endpoint)).append("') {\n");
            switch (step.cardinality()) {
                case "ONE_TO_ONE" -> {
                    sb.append("            try {\n");
                    sb.append("                $body = $this->readBody($conn, $buf, $headers);\n");
                    sb.append("            } catch (\\LengthException) {\n");
                    sb.append("                $this->sendJson($conn, 413, ['status' => 'ERROR', 'code' => 'PAYLOAD_TOO_LARGE'], true);\n");
                    sb.append("                return false;\n");
                    sb.append("            }\n");
                    sb.append("            if (!$this->verifyHmac($headers, 'POST', $path, $body)) {\n");
                    sb.append("                $this->sendJson($conn, 401, ['status' => 'ERROR', 'code' => 'UNAUTHORIZED'], $closeAfter);\n");
                    sb.append("                return !$closeAfter;\n");
                    sb.append("            }\n");
                    sb.append("            $env = self::envEntries(TpfJson::parseExact($body));\n");
                    sb.append("            $ctxMap = self::envEntries($env['context'] ?? []);\n");
                    sb.append("            $versionTag = isset($ctxMap['versionTag']) ? (string) $ctxMap['versionTag'] : null;\n");
                    sb.append("            $ctx = new FunctionContext('").append(escapePhp(step.stepId()))
                        .append("', ").append(step.stepIndex()).append(", $versionTag);\n");
                    sb.append("            $inp = self::decodeNamed('").append(escapePhp(step.inputCanonicalTypeId())).append("', $env['payload'] ?? null);\n");
                    sb.append("            try {\n");
                    sb.append("                $out = $this->handlers->").append(method).append("($inp, $ctx);\n");
                    sb.append("                $encodedPayload = TpfJson::encodeCanonical([\n");
                    sb.append("                    'status' => 'OK',\n");
                    sb.append("                    'outputTypeId' => '").append(escapePhp(step.outputCanonicalTypeId())).append("',\n");
                    sb.append("                    'payload' => self::encodeValue(['kind' => 'named', 'id' => '")
                        .append(escapePhp(step.outputCanonicalTypeId())).append("'], $out),\n");
                    sb.append("                ]);\n");
                    sb.append("            } catch (\\Throwable $err) {\n");
                    sb.append("                $encodedPayload = TpfJson::encodeCanonical(array_merge(['status' => 'ERROR'], self::classifyFailure($err)));\n");
                    sb.append("            }\n");
                    sb.append("            $this->sendPreparedJson($conn, 200, $encodedPayload, $closeAfter);\n");
                    sb.append("            return !$closeAfter;\n");
                }
                case "ONE_TO_MANY" -> {
                    sb.append("            try {\n");
                    sb.append("                $body = $this->readBody($conn, $buf, $headers);\n");
                    sb.append("            } catch (\\LengthException) {\n");
                    sb.append("                $this->sendJson($conn, 413, ['status' => 'ERROR', 'code' => 'PAYLOAD_TOO_LARGE'], true);\n");
                    sb.append("                return false;\n");
                    sb.append("            }\n");
                    sb.append("            if (!$this->verifyHmac($headers, 'POST', $path, $body)) {\n");
                    sb.append("                $this->sendJson($conn, 401, ['status' => 'ERROR', 'code' => 'UNAUTHORIZED'], true);\n");
                    sb.append("                return false;\n");
                    sb.append("            }\n");
                    sb.append("            $env = self::envEntries(TpfJson::parseExact($body));\n");
                    sb.append("            $ctxMap = self::envEntries($env['context'] ?? []);\n");
                    sb.append("            $versionTag = isset($ctxMap['versionTag']) ? (string) $ctxMap['versionTag'] : null;\n");
                    sb.append("            $ctx = new FunctionContext('").append(escapePhp(step.stepId()))
                        .append("', ").append(step.stepIndex()).append(", $versionTag);\n");
                    sb.append("            $inp = self::decodeNamed('").append(escapePhp(step.inputCanonicalTypeId())).append("', $env['payload'] ?? null);\n");
                    sb.append("            $this->startNdjsonResponse($conn);\n");
                    sb.append("            try {\n");
                    sb.append("                foreach ($this->handlers->").append(method).append("($inp, $ctx) as $item) {\n");
                    sb.append("                    $this->writeNdjsonChunk($conn, [\n");
                    sb.append("                        'event' => 'item',\n");
                    sb.append("                        'outputTypeId' => '").append(escapePhp(step.outputCanonicalTypeId())).append("',\n");
                    sb.append("                        'payload' => self::encodeValue(['kind' => 'named', 'id' => '")
                        .append(escapePhp(step.outputCanonicalTypeId())).append("'], $item),\n");
                    sb.append("                    ]);\n");
                    sb.append("                }\n");
                    sb.append("                $this->writeNdjsonChunk($conn, ['event' => 'complete']);\n");
                    sb.append("            } catch (\\Throwable $err) {\n");
                    sb.append("                $this->writeNdjsonChunk($conn, array_merge(['event' => 'error'], self::classifyFailure($err)));\n");
                    sb.append("            } finally {\n");
                    sb.append("                $this->writeAll($conn, \"0\\r\\n\\r\\n\");\n");
                    sb.append("            }\n");
                    sb.append("            return false;\n");
                }
                case "MANY_TO_ONE" -> {
                    sb.append("            if (!$this->verifyHmac($headers, 'POST', $path, self::STREAMING_BODY_DIGEST_SENTINEL)) {\n");
                    sb.append("                $this->sendJson($conn, 401, ['status' => 'ERROR', 'code' => 'UNAUTHORIZED'], true);\n");
                    sb.append("                return false;\n");
                    sb.append("            }\n");
                    sb.append("            $ctx = new FunctionContext('").append(escapePhp(step.stepId()))
                        .append("', ").append(step.stepIndex()).append(");\n");
                    sb.append("            $iterInputs = (function () use ($conn, &$buf, $headers): \\Generator {\n");
                    sb.append("                $sawComplete = false;\n");
                    sb.append("                foreach ($this->iterNdjsonLines($conn, $buf, $headers) as $rawLine) {\n");
                    sb.append("                    if (trim($rawLine) === '') {\n");
                    sb.append("                        continue;\n");
                    sb.append("                    }\n");
                    sb.append("                    $frame = self::envEntries(TpfJson::parseExact($rawLine));\n");
                    sb.append("                    $event = $frame['event'] ?? null;\n");
                    sb.append("                    if ($event === 'complete') {\n");
                    sb.append("                        $sawComplete = true;\n");
                    sb.append("                        break;\n");
                    sb.append("                    }\n");
                    sb.append("                    if ($event === 'error') {\n");
                    sb.append("                        throw new TpfTransientException('UPSTREAM_ERROR', (string) ($frame['message'] ?? 'Upstream stream failed'));\n");
                    sb.append("                    }\n");
                    sb.append("                    if ($event === 'item') {\n");
                    sb.append("                        yield self::decodeNamed('").append(escapePhp(step.inputCanonicalTypeId())).append("', $frame['payload'] ?? null);\n");
                    sb.append("                    }\n");
                    sb.append("                }\n");
                    sb.append("                if (!$sawComplete) {\n");
                    sb.append("                    throw new TpfTransientException('TRUNCATED_STREAM', 'Missing complete sentinel');\n");
                    sb.append("                }\n");
                    sb.append("            })();\n");
                    sb.append("            try {\n");
                    sb.append("                $out = $this->handlers->").append(method).append("($iterInputs, $ctx);\n");
                    sb.append("                while ($iterInputs->valid()) {\n");
                    sb.append("                    $iterInputs->next();\n");
                    sb.append("                }\n");
                    sb.append("                $encodedPayload = TpfJson::encodeCanonical([\n");
                    sb.append("                    'status' => 'OK',\n");
                    sb.append("                    'outputTypeId' => '").append(escapePhp(step.outputCanonicalTypeId())).append("',\n");
                    sb.append("                    'payload' => self::encodeValue(['kind' => 'named', 'id' => '")
                        .append(escapePhp(step.outputCanonicalTypeId())).append("'], $out),\n");
                    sb.append("                ]);\n");
                    sb.append("            } catch (\\Throwable $err) {\n");
                    sb.append("                $encodedPayload = TpfJson::encodeCanonical(array_merge(['status' => 'ERROR'], self::classifyFailure($err)));\n");
                    sb.append("            }\n");
                    sb.append("            $this->sendPreparedJson($conn, 200, $encodedPayload, true);\n");
                    sb.append("            return false;\n");
                }
                case "MANY_TO_MANY" -> {
                    sb.append("            if (!$this->verifyHmac($headers, 'POST', $path, self::STREAMING_BODY_DIGEST_SENTINEL)) {\n");
                    sb.append("                $this->sendJson($conn, 401, ['status' => 'ERROR', 'code' => 'UNAUTHORIZED'], true);\n");
                    sb.append("                return false;\n");
                    sb.append("            }\n");
                    sb.append("            $ctx = new FunctionContext('").append(escapePhp(step.stepId()))
                        .append("', ").append(step.stepIndex()).append(");\n");
                    sb.append("            $this->startNdjsonResponse($conn);\n");
                    sb.append("            $iterInputs = (function () use ($conn, &$buf, $headers): \\Generator {\n");
                    sb.append("                $sawComplete = false;\n");
                    sb.append("                foreach ($this->iterNdjsonLines($conn, $buf, $headers) as $rawLine) {\n");
                    sb.append("                    if (trim($rawLine) === '') {\n");
                    sb.append("                        continue;\n");
                    sb.append("                    }\n");
                    sb.append("                    $frame = self::envEntries(TpfJson::parseExact($rawLine));\n");
                    sb.append("                    $event = $frame['event'] ?? null;\n");
                    sb.append("                    if ($event === 'complete') {\n");
                    sb.append("                        $sawComplete = true;\n");
                    sb.append("                        break;\n");
                    sb.append("                    }\n");
                    sb.append("                    if ($event === 'error') {\n");
                    sb.append("                        throw new TpfTransientException('UPSTREAM_ERROR', (string) ($frame['message'] ?? 'Upstream stream failed'));\n");
                    sb.append("                    }\n");
                    sb.append("                    if ($event === 'item') {\n");
                    sb.append("                        yield self::decodeNamed('").append(escapePhp(step.inputCanonicalTypeId())).append("', $frame['payload'] ?? null);\n");
                    sb.append("                    }\n");
                    sb.append("                }\n");
                    sb.append("                if (!$sawComplete) {\n");
                    sb.append("                    throw new TpfTransientException('TRUNCATED_STREAM', 'Missing complete sentinel');\n");
                    sb.append("                }\n");
                    sb.append("            })();\n");
                    sb.append("            try {\n");
                    sb.append("                $itemCount = 0;\n");
                    sb.append("                foreach ($this->handlers->").append(method).append("($iterInputs, $ctx) as $item) {\n");
                    sb.append("                    $itemCount++;\n");
                    sb.append("                    $this->writeNdjsonChunk($conn, [\n");
                    sb.append("                        'event' => 'item',\n");
                    sb.append("                        'outputTypeId' => '").append(escapePhp(step.outputCanonicalTypeId())).append("',\n");
                    sb.append("                        'payload' => self::encodeValue(['kind' => 'named', 'id' => '")
                        .append(escapePhp(step.outputCanonicalTypeId())).append("'], $item),\n");
                    sb.append("                    ]);\n");
                    sb.append("                }\n");
                    sb.append("                while ($iterInputs->valid()) {\n");
                    sb.append("                    $iterInputs->next();\n");
                    sb.append("                }\n");
                    sb.append("                $this->writeNdjsonChunk($conn, ['event' => 'complete', 'itemCount' => $itemCount]);\n");
                    sb.append("            } catch (\\Throwable $err) {\n");
                    sb.append("                $this->writeNdjsonChunk($conn, array_merge(['event' => 'error'], self::classifyFailure($err)));\n");
                    sb.append("            } finally {\n");
                    sb.append("                $this->writeAll($conn, \"0\\r\\n\\r\\n\");\n");
                    sb.append("            }\n");
                    sb.append("            return false;\n");
                }
                default -> throw new IllegalStateException("Unexpected cardinality: " + step.cardinality());
            }
            sb.append("        }\n");
        }

        if (hasConnectors) {
            sb.append("        if ($path === '/tpf/connector/auth/challenge') {\n");
            sb.append("            try {\n");
            sb.append("                $body = $this->readBody($conn, $buf, $headers);\n");
            sb.append("            } catch (\\LengthException) {\n");
            sb.append("                $this->sendJson($conn, 413, ['status' => 'ERROR', 'code' => 'PAYLOAD_TOO_LARGE'], true);\n");
            sb.append("                return false;\n");
            sb.append("            }\n");
            sb.append("            if (!$this->verifyHmac($headers, 'POST', $path, $body)) {\n");
            sb.append("                $this->sendJson($conn, 401, ['status' => 'ERROR', 'code' => 'unauthorized'], $closeAfter);\n");
            sb.append("                return !$closeAfter;\n");
            sb.append("            }\n");
            sb.append("            $env = self::envEntries(TpfJson::parseExact($body));\n");
            sb.append("            $rawChallenge = $env['challenge'] ?? null;\n");
            sb.append("            $challenge = is_string($rawChallenge) ? trim($rawChallenge) : '';\n");
            sb.append("            if ($challenge === '' || strlen($challenge) > 256) {\n");
            sb.append("                $this->sendJson($conn, 400, ['status' => 'ERROR', 'code' => 'invalid_challenge'], $closeAfter);\n");
            sb.append("                return !$closeAfter;\n");
            sb.append("            }\n");
            sb.append("            $proof = hash_hmac('sha256', \"tpf-connector-listener-auth-v1\\n{$challenge}\", $this->sharedSecret);\n");
            sb.append("            $this->sendJson($conn, 200, ['status' => 'OK', 'challenge' => $challenge, 'proof' => $proof], $closeAfter);\n");
            sb.append("            return !$closeAfter;\n");
            sb.append("        }\n");
        }

        for (CompiledConnectorOperation q : plan.polyglotQueries()) {
            String method = "query" + toPascal(q.operationId());
            sb.append("        if ($path === '").append(escapePhp(q.dispatchPath())).append("') {\n");
            sb.append("            try {\n");
            sb.append("                $body = $this->readBody($conn, $buf, $headers);\n");
            sb.append("            } catch (\\LengthException) {\n");
            sb.append("                $this->sendJson($conn, 413, ['status' => 'ERROR', 'code' => 'PAYLOAD_TOO_LARGE'], true);\n");
            sb.append("                return false;\n");
            sb.append("            }\n");
            sb.append("            if (!$this->verifyHmac($headers, 'POST', $path, $body)) {\n");
            sb.append("                $this->sendJson($conn, 401, ['outcome' => 'AUTH_REQUIRED', 'code' => 'unauthorized'], $closeAfter);\n");
            sb.append("                return !$closeAfter;\n");
            sb.append("            }\n");
            sb.append("            $env = self::envEntries(TpfJson::parseExact($body));\n");
            sb.append("            $inp = self::decodeNamed('").append(escapePhp(q.inputCanonicalTypeId())).append("', $env['input'] ?? null);\n");
            sb.append("            $scope = isset($env['scope']) ? (string) $env['scope'] : null;\n");
            sb.append("            $ctx = new QueryConnectorContext('").append(escapePhp(q.operationId()))
                .append("', self::stringMap($env['secrets'] ?? []), $scope);\n");
            sb.append("            $res = $this->connectors->").append(method).append("($inp, $ctx);\n");
            sb.append("            if (($res['outcome'] ?? null) === 'FOUND') {\n");
            sb.append("                $res['payload'] = self::encodeValue(['kind' => 'named', 'id' => '")
                .append(escapePhp(q.outputCanonicalTypeId())).append("'], $res['payload'] ?? null);\n");
            sb.append("            }\n");
            sb.append("            $this->sendJson($conn, 200, $res, $closeAfter);\n");
            sb.append("            return !$closeAfter;\n");
            sb.append("        }\n");
        }

        for (CompiledConnectorOperation c : plan.polyglotCommands()) {
            String base = toPascal(c.operationId());
            sb.append("        if ($path === '").append(escapePhp(c.dispatchPath())).append("') {\n");
            sb.append("            try {\n");
            sb.append("                $body = $this->readBody($conn, $buf, $headers);\n");
            sb.append("            } catch (\\LengthException) {\n");
            sb.append("                $this->sendJson($conn, 413, ['status' => 'ERROR', 'code' => 'PAYLOAD_TOO_LARGE'], true);\n");
            sb.append("                return false;\n");
            sb.append("            }\n");
            sb.append("            if (!$this->verifyHmac($headers, 'POST', $path, $body)) {\n");
            sb.append("                $this->sendJson($conn, 401, ['outcome' => 'TERMINAL_FAILURE', 'code' => 'unauthorized'], $closeAfter);\n");
            sb.append("                return !$closeAfter;\n");
            sb.append("            }\n");
            sb.append("            $env = self::envEntries(TpfJson::parseExact($body));\n");
            sb.append("            $inp = self::decodeNamed('").append(escapePhp(c.inputCanonicalTypeId())).append("', $env['input'] ?? null);\n");
            sb.append("            $di = self::envEntries($env['dispatchIdentity'] ?? []);\n");
            sb.append("            $ident = new CommandDispatchIdentity(\n");
            sb.append("                (string) ($di['commandId'] ?? ''),\n");
            sb.append("                (string) ($di['occurrenceId'] ?? ''),\n");
            sb.append("                (string) ($di['attemptId'] ?? ''),\n");
            sb.append("                (string) ($di['providerIdempotencyKey'] ?? ''),\n");
            sb.append("            );\n");
            sb.append("            $scope = isset($env['scope']) ? (string) $env['scope'] : null;\n");
            sb.append("            $ctx = new CommandConnectorContext('").append(escapePhp(c.operationId()))
                .append("', $ident, self::stringMap($env['secrets'] ?? []), $scope);\n");
            sb.append("            $res = $this->connectors->dispatch").append(base).append("($inp, $ctx);\n");
            sb.append("            if (($res['outcome'] ?? null) === 'SUCCEEDED') {\n");
            sb.append("                $res['payload'] = self::encodeValue(['kind' => 'named', 'id' => '")
                .append(escapePhp(c.outputCanonicalTypeId())).append("'], $res['payload'] ?? null);\n");
            sb.append("            }\n");
            sb.append("            $this->sendJson($conn, 200, $res, $closeAfter);\n");
            sb.append("            return !$closeAfter;\n");
            sb.append("        }\n");
            if (c.reconciliationSupported() && c.reconcilePath().isPresent()) {
                sb.append("        if ($path === '").append(escapePhp(c.reconcilePath().orElseThrow())).append("') {\n");
                sb.append("            try {\n");
                sb.append("                $body = $this->readBody($conn, $buf, $headers);\n");
                sb.append("            } catch (\\LengthException) {\n");
                sb.append("                $this->sendJson($conn, 413, ['status' => 'ERROR', 'code' => 'PAYLOAD_TOO_LARGE'], true);\n");
                sb.append("                return false;\n");
                sb.append("            }\n");
                sb.append("            if (!$this->verifyHmac($headers, 'POST', $path, $body)) {\n");
                sb.append("                $this->sendJson($conn, 401, ['outcome' => 'UNRESOLVED', 'code' => 'unauthorized'], $closeAfter);\n");
                sb.append("                return !$closeAfter;\n");
                sb.append("            }\n");
                sb.append("            $env = self::envEntries(TpfJson::parseExact($body));\n");
                sb.append("            $di = self::envEntries($env['dispatchIdentity'] ?? []);\n");
                sb.append("            $ident = new CommandDispatchIdentity(\n");
                sb.append("                (string) ($di['commandId'] ?? ''),\n");
                sb.append("                (string) ($di['occurrenceId'] ?? ''),\n");
                sb.append("                (string) ($di['attemptId'] ?? ''),\n");
                sb.append("                (string) ($di['providerIdempotencyKey'] ?? ''),\n");
                sb.append("            );\n");
                sb.append("            $ctx = new CommandReconcileContext('").append(escapePhp(c.operationId()))
                    .append("', (string) ($env['recoveryTargetIdentity'] ?? ''), $ident, self::stringMap($env['secrets'] ?? []));\n");
                sb.append("            $res = $this->connectors->reconcile").append(base).append("($ctx);\n");
                sb.append("            if (($res['outcome'] ?? null) === 'CONFIRMED_SUCCEEDED') {\n");
                sb.append("                $res['payload'] = self::encodeValue(['kind' => 'named', 'id' => '")
                    .append(escapePhp(c.outputCanonicalTypeId())).append("'], $res['payload'] ?? null);\n");
                sb.append("            }\n");
                sb.append("            $this->sendJson($conn, 200, $res, $closeAfter);\n");
                sb.append("            return !$closeAfter;\n");
                sb.append("        }\n");
            }
        }

        sb.append("        $this->sendJson($conn, 404, ['status' => 'ERROR', 'disposition' => 'UNCLASSIFIED', 'code' => 'NOT_FOUND', 'message' => \"Unknown route {$path}\"], $closeAfter);\n");
        sb.append("        return !$closeAfter;\n");
        sb.append("    }\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String renderPhpMetaDef(PipelineTemplateTypeDefinition def) {
        if (def instanceof PipelineTemplateTypeDefinition.RecordType record) {
            StringBuilder sb = new StringBuilder("['kind' => 'record', 'fields' => [");
            List<PipelineTemplateTypeDefinition.Field> sorted = record.fields().stream()
                .sorted(Comparator.comparing(PipelineTemplateTypeDefinition.Field::name))
                .toList();
            for (int i = 0; i < sorted.size(); i++) {
                var f = sorted.get(i);
                if (i > 0) sb.append(", ");
                sb.append("'").append(escapePhp(f.name())).append("' => ['type' => ")
                    .append(renderPhpMetaRef(f.type())).append(", 'repeated' => ")
                    .append(f.repeated() ? "true" : "false").append("]");
            }
            sb.append("]]");
            return sb.toString();
        }
        if (def instanceof PipelineTemplateTypeDefinition.WrapperType wrapper) {
            return "['kind' => 'wrapper', 'wraps' => '" + escapePhp(wrapper.wraps().name()) + "']";
        }
        if (def instanceof PipelineTemplateTypeDefinition.AliasType alias) {
            return "['kind' => 'alias', 'target' => " + renderPhpMetaRef(alias.target()) + "]";
        }
        PipelineTemplateTypeDefinition.UnionType union = (PipelineTemplateTypeDefinition.UnionType) def;
        StringBuilder sb = new StringBuilder("['kind' => 'union', 'variants' => [");
        List<PipelineTemplateTypeDefinition.Variant> sorted = union.variants().values().stream()
            .sorted(Comparator.comparing(PipelineTemplateTypeDefinition.Variant::discriminator))
            .toList();
        for (int i = 0; i < sorted.size(); i++) {
            var v = sorted.get(i);
            if (i > 0) sb.append(", ");
            sb.append("'").append(escapePhp(v.discriminator())).append("' => ['class' => '")
                .append(escapePhp(union.name() + "_" + toPascal(v.discriminator()))).append("', 'payload' => ")
                .append(renderPhpMetaRef(v.payload())).append("]");
        }
        sb.append("]]");
        return sb.toString();
    }

    private static String renderPhpMetaRef(PipelineTemplateTypeReference ref) {
        if (ref instanceof PipelineTemplateTypeReference.Named named) {
            return "['kind' => 'named', 'id' => '" + escapePhp(named.name()) + "']";
        }
        if (ref instanceof PipelineTemplateTypeReference.Scalar scalar) {
            return "['kind' => 'scalar', 'id' => '" + escapePhp(scalar.name()) + "']";
        }
        if (ref instanceof PipelineTemplateTypeReference.MapType map) {
            return "['kind' => 'map', 'value' => " + renderPhpMetaRef(map.valueType()) + "]";
        }
        throw new IllegalArgumentException("Unsupported canonical type reference: " + ref);
    }

    private static String toPascal(String raw) {
        String camel = PolyglotCompiler.toCamelCase(raw);
        if (camel.isEmpty()) {
            return "";
        }
        return Character.toUpperCase(camel.charAt(0)) + camel.substring(1);
    }

    private static String sanitizePhpComment(String value) {
        return value.replace("\r", "\\r").replace("\n", "\\n");
    }

    private static String escapePhp(String value) {
        return value
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\r", "\\r")
            .replace("\n", "\\n");
    }
}
