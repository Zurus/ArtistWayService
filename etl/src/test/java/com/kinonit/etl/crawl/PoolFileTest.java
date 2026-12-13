package com.kinonit.etl.crawl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PoolFileTest {

    @TempDir
    Path tmp;

    @Test
    void parsesHeaderDuplicatesAndComments() throws Exception {
        Path csv = tmp.resolve("pool.csv");
        Files.writeString(csv, """
                tmdb_id,name,movies_in_sample
                3223,Robert Downey Jr.,6
                16851,Josh Brolin,6
                # комментарий
                3223,Robert Downey Jr.,6
                505710,Zendaya,5

                """);
        assertEquals(List.of(3223L, 16851L, 505710L), PoolFile.readPersonIds(csv));
    }

    @Test
    void singleColumnIds() throws Exception {
        Path csv = tmp.resolve("ids.csv");
        Files.writeString(csv, "9\n1\n9\n");
        assertEquals(List.of(1L, 9L), PoolFile.readPersonIds(csv));
    }

    @Test
    void emptyFile() throws Exception {
        Path csv = tmp.resolve("empty.csv");
        Files.writeString(csv, "");
        assertTrue(PoolFile.readPersonIds(csv).isEmpty());
    }
}
