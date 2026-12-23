package org.fuin.porelo.forge.github.fake;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.fuin.porelo.planted.Unlisted;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * Holds this module to the Porelo packages of the modules its pom declares directly. Harm: a class
 * that reaches a Porelo module only through another dependency, or one the module may not use.
 */
class PackageRelationsTest {

    /** This module's own packages. */
    private static final String OWN = "org.fuin.porelo.forge.github.fake..";

    /**
     * Each Porelo artifact the pom declares outside test scope, with its packages, nested ones
     * exact.
     */
    private static final Map<String, String> ALLOWED =
            Map.of(
                    "porelo-forge-client-github",
                    "org.fuin.porelo.forge.github..",
                    "porelo-forge-http",
                    "org.fuin.porelo.forge.http");

    @Test
    void usesOnlyThePackagesOfWhatItsPomDeclares() {
        rule().check(imported());
    }

    @Test
    void theListIsThePomsDirectPoreloDependencies() throws Exception {
        assertThat(declared(Path.of("pom.xml")))
                .as("the Porelo artifacts pom.xml declares outside test scope")
                .isEqualTo(new TreeSet<>(ALLOWED.keySet()));
    }

    @Test
    void theImportHoldsThisModuleAndEveryListedPackage() {
        final JavaClasses classes = imported();
        Stream.concat(Stream.of(OWN), ALLOWED.values().stream())
                .forEach(
                        pkg ->
                                assertThat(classes.stream().anyMatch(resideInAPackage(pkg)::test))
                                        .as("the import holds classes of %s", pkg)
                                        .isTrue());
    }

    @Test
    void aClassThatReachesAnUnlistedPackageBreaksTheRule() {
        assertThatThrownBy(() -> rule().check(imported(PlantedReach.class, Unlisted.class)))
                .as("the rule with a planted class that uses a package no module lists")
                .hasMessageContaining(PlantedReach.class.getName());
    }

    private static ArchRule rule() {
        final List<String> allowed = new ArrayList<>(ALLOWED.values());
        allowed.add(OWN);
        return noClasses()
                .that()
                .resideInAPackage(OWN)
                .should()
                .dependOnClassesThat(
                        resideInAPackage("org.fuin.porelo..")
                                .and(not(resideInAnyPackage(allowed.toArray(String[]::new)))))
                .because("a module uses only the Porelo packages of the modules its pom declares");
    }

    /** The main classes, and the planted test classes named. */
    private static JavaClasses imported(final Class<?>... planted) {
        final List<String> files =
                Stream.of(planted)
                        .map(type -> type.getName().replace('.', '/') + ".class")
                        .toList();
        return new ClassFileImporter()
                .withImportOption(
                        location ->
                                ImportOption.Predefined.DO_NOT_INCLUDE_TESTS.includes(location)
                                        || files.stream().anyMatch(location::contains))
                .importPackages("org.fuin.porelo");
    }

    /**
     * The Porelo artifacts a pom's own {@code dependencies} name outside test and provided scope.
     */
    static Set<String> declared(final Path pom) throws Exception {
        final DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        final Element project =
                factory.newDocumentBuilder().parse(pom.toFile()).getDocumentElement();
        final Set<String> found = new TreeSet<>();
        for (final Element dependencies : children(project, "dependencies")) {
            for (final Element dependency : children(dependencies, "dependency")) {
                final String group = text(dependency, "groupId");
                final String scope = text(dependency, "scope");
                if ((group.equals("org.fuin.porelo") || group.equals("${project.groupId}"))
                        && !scope.equals("test")
                        && !scope.equals("provided")) {
                    found.add(text(dependency, "artifactId"));
                }
            }
        }
        return found;
    }

    private static List<Element> children(final Element parent, final String name) {
        final List<Element> found = new ArrayList<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && element.getTagName().equals(name)) {
                found.add(element);
            }
        }
        return found;
    }

    private static String text(final Element parent, final String name) {
        final List<Element> found = children(parent, name);
        return found.isEmpty() ? "" : found.getFirst().getTextContent().strip();
    }
}
