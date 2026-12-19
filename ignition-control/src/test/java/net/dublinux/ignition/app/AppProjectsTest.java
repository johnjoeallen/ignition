package net.dublinux.ignition.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import org.junit.jupiter.api.Test;

class AppProjectsTest {

    @Test
    void aFreeProjectNameIsUsedAsIs() {
        assertThat(AppProjects.free("app-z-shop", Set.of("app-z-other"))).isEqualTo("app-z-shop");
    }

    @Test
    void aNameStillHeldByARenamedAppGetsANumber() {
        // "shop" was renamed to "store" but still lives under app-z-shop; a new "shop" must not share it
        assertThat(AppProjects.free("app-z-shop", Set.of("app-z-shop"))).isEqualTo("app-z-shop-2");
        assertThat(AppProjects.free("app-z-shop", Set.of("app-z-shop", "app-z-shop-2"))).isEqualTo("app-z-shop-3");
    }

    @Test
    void theDefaultProjectKeepsItsOldShape() {
        assertThat(AppProjects.derived("z", "shop", Channel.RELEASE)).isEqualTo("app-z-shop");
        assertThat(AppProjects.derived("z", "shop", Channel.DEV)).isEqualTo("app-z-shop-dev");
    }

    @Test
    void renameNamesAreChecked() {
        assertThat(RenameService.nameProblem("shop", "store")).isNull();
        assertThat(RenameService.nameProblem("shop", "shop")).contains("already");
        assertThat(RenameService.nameProblem("shop", "Store")).isNotNull();
        assertThat(RenameService.nameProblem("shop", "store-")).isNotNull();
        assertThat(RenameService.nameProblem("shop", "store-pr-7")).contains("PR previews");
        assertThat(RenameService.nameProblem("shop", "")).isNotNull();
    }
}
