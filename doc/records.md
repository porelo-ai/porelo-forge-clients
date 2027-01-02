# How a client's records are made

Every client module gets one Java record per schema its operations use, generated at build time from its forge's
OpenAPI description. The calls are written by hand; only the records are generated. The decisions behind this page
are in [decisions.md](decisions.md).

## The extract

A client keeps a filtered extract of its forge's description in `src/main/openapi/`, made by
[openapi-extract](../openapi-extract/README.md), a Java command that the client's `pom.xml` runs through
`exec-maven-plugin`. The extract's `info` names the source's URL, pinned by commit, and its SHA-256 digest; the
module's `README.md` carries the description's license notice.

- `fetch` downloads the pinned source. It follows redirects but never from HTTPS to HTTP, sends no credential, and
  refuses an answer other than 200, naming the source, and a body over 64 MB. It refuses the body, before anything is
  written, when its digest differs.
- `fetch` then replaces a template's placeholders (`--replace`), keeps the listed operations and webhooks and the
  components they reach, and nothing else. A property a forge sends but its description lacks is added by name
  (`--add-property`), refused when the description already has it, and recorded in the extract's
  `info.x-extracted-from.added`.
- `check` runs in every build, in the client's `validate` phase, and fails naming a listed operation missing from the
  extract, an operation in it that is not listed, and a component nothing listed reaches.

## The generator

openapi-generator's `spring` generator, models only, is configured once at the plugin's level in the root's
`pluginManagement` and run by the execution `records` in a client module's `generate-sources`, which names its extract
and package. It reads OpenAPI 3.1 with its `webhooks`, and Swagger 2.0, as they are. Another project using the
[templates](../openapi-templates/README.md) copies all of these options, since each one left out writes code that needs
Spring or skips the null checks:

- `generatorName=spring`, `library=spring-boot`, `generateApis=false`, `generateModelTests=false`,
  `generateModelDocumentation=false`, and `supportingFilesToGenerate=package-info.java`: without it the generator
  writes Spring's application classes; with supporting files turned off it writes no `@NullMarked` `package-info.java`,
  and NullAway checks nothing.
- `importMapping DateTimeFormat=java.time.OffsetDateTime` and `openapiNormalizer
  REMOVE_ANYOF_ONEOF_AND_KEEP_PROPERTIES_ONLY=true`.
- `typeMapping set=SequencedSet`, `importMapping SequencedSet=java.util.SequencedSet` and `importMapping
  JsonDeserialize=java.util.LinkedHashSet`: without them a set needs `jackson-databind` to compile, or loses its order.
- configOptions `useRecords=true`, `useJspecify=true`, `useSpringBoot3=true` or `useSpringBoot4=true` (records need
  one of them), `useJakartaEe=true`, `openApiNullable=false`, `useBeanValidation=false`, `annotationLibrary=none`,
  `documentationProvider=none`, `hideGenerationTimestamp=true` and `containerDefaultToNull=true`: without the last a
  list left out is filled with `[]`, which clears what the forge holds.

The root's `pom.xml` holds them all.

The generated code compiles with only `jackson-annotations` and `jspecify` on the class path, nothing of Spring or
Jakarta; [openapi-records](../openapi-records/README.md) holds that with a small fixture description.

## The overridden templates

- **Where they are**: the module [openapi-templates](../openapi-templates/README.md), published under Apache-2.0
  for other projects.
- **How they are read**: the clients' build reads them from its sources by `templateDirectory`, so a build that
  stops before `package` reads the templates of the working tree; another project reads them from the jar by
  `templateResourcePath`.
- **What each is**: a copy of the pinned generator's own template with the changes listed below. A test fails,
  naming the template, when the pinned generator's template differs from the one an override was copied from, so
  moving the pin re-copies each.

The changes:

- `model.mustache`, `record.mustache`, `pojo.mustache` and an empty `generatedAnnotation.mustache` leave out
  Spring's `@DateTimeFormat` and `jakarta.annotation.Generated`. The import of `DateTimeFormat` the generator still
  adds for every date is mapped to `java.time.OffsetDateTime`, a harmless duplicate.
- `record.mustache` and `pojo.mustache` leave out the annotation `@JsonDeserialize` of `jackson-databind` the generator
  puts on a set, whose import is mapped to `java.util.LinkedHashSet`. It kept the set's order; the type `SequencedSet`
  does that now, which Jackson reads into a `LinkedHashSet`.
- `jackson_annotations.mustache` marks a required field `@JsonProperty(required = true)`, which Jackson enforces on a
  record's creator. `record.mustache` adds a compact constructor that refuses null in a required field the
  description does not let be null, naming the JSON field; a required field gets no default.
- `record.mustache` gives every record one compact constructor, which also holds each list, set and map the record
  carries as an unmodifiable copy: a set and a map in their order, and a list of maps or of lists one level down as
  well. A null field stays null, since a null list means "not sent". A list or set of plain items, or the inner list
  of a list of lists, whose items the description lets be null, a nullable type or any value (`items: {}`), keeps a
  null item; anywhere else a null item is refused with the field's name, a null list or map inside a list of lists or
  of maps too. A container it does not copy - a set or map of containers, a list of sets, or nesting deeper than one
  level - writes a call of `<field>_is_a_container_the_templates_do_not_copy()`, which does not exist, so the compile
  fails naming the field. An untyped value is
  made unmodifiable by each client's reader of untyped values, which copies every map and list inside it.
  Each list is a `Collections.unmodifiableList` over an `ArrayList`, never `List.copyOf` or `Stream.toList()`: their
  class holds an array field, for which Jackson creates an array of the item's class, and a native program that
  registers the JDK's collections refuses an array class that is not registered.
- `enumClass.mustache`, `enumOuterClass.mustache`, `additionalProperties.mustache`, `oneof_interface.mustache` and the
  record's discriminator accessor say `@Nullable` where the generator's code returns null.
- `additionalProperties.mustache` refuses a null for an undeclared property, which Jackson hands to the setter past
  the mapper's setting for nulls in a map. Under `useSpringBoot4` such a schema becomes a record instead, whose
  compact constructor refuses the null the same way and whose `getAdditionalProperty` is `@Nullable`;
  `openapi-records` generates its fixture a second time that way.
- The normalizer `REMOVE_ANYOF_ONEOF_AND_KEEP_PROPERTIES_ONLY` drops a `oneOf` or `anyOf` that only narrows its
  schema's own properties, and `fetch` drops that schema's `discriminator`, since without its `oneOf` the generator
  would make it a class. A schema that keeps `additionalProperties` stays a class.

The overrides cover the shapes of the extracts kept here. A shape they do not - a class with a required field or a
parent, a `byte[]` or qualified type behind an added `@Nullable`, a `oneOf` branch without its discriminator - fails
its client's compile under NullAway, naming the file.

## Reading an answer

Every reader of a client - its calls, GraphQL answers and webhook deliveries - is built with a strictness, the
caller's choice. By default it is lenient; the tests build it strict.

| In the answer | Lenient | Strict |
|---|---|---|
| A field the record does not know | ignored | refused, naming it |
| A required field missing, or null where the description does not allow null | refused | refused |
| A required field that may be null, set to null | read as null | read as null |
| An optional field absent or null | read as null | read as null |
| An enum value the record does not know, the enum not nullable | refused | refused |
| An enum value the record does not know, the enum nullable | read as null | read as null |

The record itself names the field or value it refuses. A client's exception names only an unknown field, and says of
any other refusal that the JSON is invalid or a required field is missing, because Jackson's messages can carry the
answer, credentials included.

A field is `@Nullable` exactly when the description lets it be absent or null. Swagger 2.0 cannot say null, so there
every field that is not required is `@Nullable`. A JSON name that is not a Java name, such as `+1` and `-1`, gets one
that compiles and reads it back.

A list or map left null stays null, in an answer as in a request. The GitHub client leaves every null field out of a
request, so an update sends only what its caller set: GitHub reads an empty list as "remove all", so `[]` is sent only
when the caller gives it.
