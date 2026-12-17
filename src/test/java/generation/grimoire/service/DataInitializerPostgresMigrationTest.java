package generation.grimoire.service;

import generation.grimoire.repository.AlchemyRecipeRepository;
import generation.grimoire.repository.AnomalieRepository;
import generation.grimoire.repository.EquipmentRepository;
import generation.grimoire.repository.PersonnageRepository;
import generation.grimoire.repository.SpiritualiteRepository;
import generation.grimoire.repository.VoieRepository;
import generation.grimoire.repository.auth.UserRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DataInitializerPostgresMigrationTest {

    @Test
    @SuppressWarnings("unchecked")
    void migrateLegacyAnomalieTypes_usesStandardAnsiSqlWithoutMysqlBackticks() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.execute(any(ConnectionCallback.class)))
                .thenReturn(true)   // hasTable
                .thenReturn(true);  // hasLegacyCol

        DataInitializerService service = new DataInitializerService(
                mock(VoieRepository.class),
                mock(SpiritualiteRepository.class),
                mock(UserRepository.class),
                mock(AnomalieRepository.class),
                mock(EquipmentRepository.class),
                mock(AlchemyRecipeRepository.class),
                mock(PersonnageRepository.class),
                jdbcTemplate
        );

        service.migrateLegacyAnomalieTypes();

        ArgumentCaptor<String> updateSql = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).update(updateSql.capture());
        assertThat(updateSql.getValue())
                .doesNotContain("`")
                .doesNotContain("DATABASE()")
                .contains("is_magic_object = FALSE");

        verify(jdbcTemplate).execute("ALTER TABLE anomalie DROP COLUMN is_magic_object");
    }

    @Test
    void runLegacyAchievementFixes_isolatesFailuresWithoutThrowing() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.update(anyString())).thenThrow(new RuntimeException("relation does not exist"));

        DataInitializerService service = new DataInitializerService(
                mock(VoieRepository.class),
                mock(SpiritualiteRepository.class),
                mock(UserRepository.class),
                mock(AnomalieRepository.class),
                mock(EquipmentRepository.class),
                mock(AlchemyRecipeRepository.class),
                mock(PersonnageRepository.class),
                jdbcTemplate
        );

        service.runLegacyAchievementFixes();

        verify(jdbcTemplate, times(4)).update(anyString());
    }
}
