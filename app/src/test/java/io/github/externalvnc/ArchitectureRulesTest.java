package io.github.externalvnc;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Automated architecture layering verification enforcing AGENTS.md boundaries:
 * {@code Controller -> Service -> Domain -> Repo} and pure-Java isolation of {@code common},
 * {@code domain}, {@code service}, and RFB protocol/codec packages (FR-12).
 */
public class ArchitectureRulesTest {
    private static final String BASE = "io.github.externalvnc";
    private static JavaClasses productionClasses;

    @BeforeClass
    public static void importProductionClasses() {
        ImportOption excludeAndroidUnitTests = location ->
                !location.contains("/debugUnitTest/")
                        && !location.contains("/test/")
                        && !location.contains("Test.class");
        productionClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .withImportOption(excludeAndroidUnitTests)
                .importPackages(BASE);
    }

    @Test
    public void commonMustBePureJavaAndIndependentOfUpperLayers() {
        noClasses()
                .that().resideInAPackage(BASE + ".common..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        BASE + ".app..",
                        BASE + ".controller..",
                        BASE + ".service..",
                        BASE + ".domain..",
                        BASE + ".repo..",
                        "android..",
                        "androidx..")
                .check(productionClasses);
    }

    @Test
    public void domainMustBePureJavaAndDependOnlyOnCommonAndRepoContracts() {
        noClasses()
                .that().resideInAPackage(BASE + ".domain..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        BASE + ".app..",
                        BASE + ".controller..",
                        BASE + ".service..",
                        BASE + ".repo.database..",
                        BASE + ".repo.http..",
                        BASE + ".repo.manager..",
                        "android..",
                        "androidx..")
                .check(productionClasses);
    }

    @Test
    public void serviceMustBePureJavaAndNeverTouchControllerOrRepoImplementations() {
        noClasses()
                .that().resideInAPackage(BASE + ".service..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        BASE + ".app..",
                        BASE + ".controller..",
                        BASE + ".repo.database..",
                        BASE + ".repo.http..",
                        BASE + ".repo.manager..",
                        "android..",
                        "androidx..")
                .check(productionClasses);
    }

    @Test
    public void controllerMustNotBypassServiceIntoDomainOrRepo() {
        noClasses()
                .that().resideInAPackage(BASE + ".controller..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        BASE + ".domain..",
                        BASE + ".repo..")
                .check(productionClasses);
    }

    @Test
    public void repoDatabaseMustNotDependOnUpperLayersOrPeerRepos() {
        noClasses()
                .that().resideInAPackage(BASE + ".repo.database..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        BASE + ".app..",
                        BASE + ".controller..",
                        BASE + ".service..",
                        BASE + ".domain..",
                        BASE + ".repo.http..",
                        BASE + ".repo.manager..")
                .check(productionClasses);
    }

    @Test
    public void repoManagerMustNotDependOnUpperLayersOrPeerRepos() {
        noClasses()
                .that().resideInAPackage(BASE + ".repo.manager..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        BASE + ".app..",
                        BASE + ".controller..",
                        BASE + ".service..",
                        BASE + ".domain..",
                        BASE + ".repo.database..",
                        BASE + ".repo.http..")
                .check(productionClasses);
    }

    @Test
    public void hpAdmissionCannotOpenSocketsOrFallbackToExistingTransports() {
        String hp = BASE + ".repo.manager.hp..";
        noClasses().that().resideInAPackage(hp)
                .should().dependOnClassesThat().resideInAnyPackage(
                        BASE + ".repo", BASE + ".repo.manager.rfb..", BASE + ".repo.manager.rdp..",
                        "java.net..", "javax.net..", "java.nio.channels..", "android..", "androidx..")
                .check(productionClasses);
        noClasses().that().resideOutsideOfPackage(hp)
                .should().dependOnClassesThat().resideInAPackage(hp)
                .check(productionClasses);
    }

    @Test
    public void localCodecAdapterMustNotReachNetworkOrRemoteProtocols() {
        noClasses()
                .that().resideInAPackage(BASE + ".repo.manager.mediacodec..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        BASE + ".repo.manager.rfb..", BASE + ".repo.manager.rdp..", BASE + ".repo.manager.hp..",
                        "java.net..", "javax.net..", "java.nio.channels..", "android.net..")
                .check(productionClasses);
    }

    @Test
    public void rfbProtocolAndCodecsMustRemainPureJavaExceptConnectivityAdapters() {
        noClasses()
                .that().resideInAPackage(BASE + ".repo.manager.rfb..")
                .and().haveSimpleNameNotStartingWith("RfbConnections")
                .and().haveSimpleNameNotStartingWith("TailnetNetwork")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "android..",
                        "androidx..")
                .check(productionClasses);
    }

    @Test
    public void rfbCodecsMustNotDependOnRfbClientOrTransportManagers() {
        noClasses()
                .that().resideInAPackage(BASE + ".repo.manager.rfb.codec..")
                .should().dependOnClassesThat().haveSimpleNameContaining("RfbClient")
                .check(productionClasses);
    }
}
