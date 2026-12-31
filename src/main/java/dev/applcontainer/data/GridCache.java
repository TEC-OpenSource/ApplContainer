package dev.applcontainer.data;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.Jdbc;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.MetadataRepository;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.*;

/** Only the two grids share these reads. Never cache an actor, a grant, or an editable flag. */
@Component
public class GridCache {
    private record Generation(UUID structure, UUID data, long started) {
        Generation(UUID structure) {
            this(structure, UUID.randomUUID(), System.nanoTime());
        }
    }

    private record Structure(long id, long relation, long version, String name, UUID generation) {}
    private record Definition(TableInfo table, String columns, int weight) {}
    private record Block(Structure structure, UUID generation, String columns, int offset) {}
    record CachedRow(Map<String, String> fields, String revision) {}
    record Slice(List<CachedRow> values, boolean more) {}
    record View(TableInfo table, Slice slice, String snapshot) {}

    // A small change marker is needed between HTTP requests even when row caching is off.
    private final Cache<Long, Generation> generations = Caffeine.newBuilder().maximumSize(8192).build();
    private final Cache<Structure, Definition> structures;
    private final Cache<Block, Slice> blocks;
    private final Store crud;
    private final MetadataRepository metadata;
    private final DataRepository repo;
    private final ObjectMapper json;
    private final boolean enabled;
    private final long dataTtlNanos;
    private final int first;

    public GridCache(
            Store crud, MetadataRepository metadata, DataRepository repo, ObjectMapper json,
            @Value("${app.cache-enabled}") boolean enabled,
            @Value("${app.cache-metadata-ttl}") int metadataTtl,
            @Value("${app.cache-data-ttl}") int dataTtl,
            @Value("${app.cache-max-size-mb}") int megabytes,
            @Value("${app.grid-initial-rows}") int initial) {
        this.crud = crud;
        this.metadata = metadata;
        this.repo = repo;
        this.json = json;
        this.enabled = enabled;
        if (initial < 1) throw new IllegalArgumentException("GRID_INITIAL_ROWS");
        if (metadataTtl < 1) throw new IllegalArgumentException("CACHE_METADATA_TTL");
        if (dataTtl < 1) throw new IllegalArgumentException("CACHE_DATA_TTL");
        if (megabytes < 1) throw new IllegalArgumentException("CACHE_MAX_SIZE_MB");
        first = initial;
        dataTtlNanos = Duration.ofSeconds(dataTtl).toNanos();
        long bytes = megabytes * 1024L * 1024L;
        structures = Caffeine.newBuilder().maximumWeight(bytes / 16)
                .weigher((Structure key, Definition definition) -> definition.weight())
                .expireAfterWrite(Duration.ofSeconds(metadataTtl)).build();
        blocks = Caffeine.newBuilder().maximumWeight(bytes - bytes / 16)
                .weigher((Block key, Slice slice) -> weight(slice))
                .expireAfterWrite(Duration.ofSeconds(dataTtl)).build();
    }

    // Account for the row map, digest, entries, strings and references, not just the wire size.
    private static int weight(Slice slice) {
        long bytes = 256;
        for (var row : slice.values()) {
            bytes += 384;
            for (var field : row.fields().entrySet())
                bytes += 160L + 2L * (field.getKey().length() + (field.getValue() == null ? 0 : field.getValue().length()));
        }
        return (int) Math.min(Integer.MAX_VALUE, bytes);
    }

    // Advance the namespace after commit. A slow reader can only populate its old generation.
    void changed(long id) {
        generations.asMap().computeIfPresent(id, (key, old) -> new Generation(old.structure()));
    }

    public void refresh(long id) {
        generations.invalidate(id);
    }

    View read(Access.Entry entry, Access.Actor actor, Access.Policy grants, int max, int offset, String snapshot) {
        long id = entry.id();
        // Expire a table's pages together on a new visit, even if the last pages were filled later.
        var generation = generations.asMap().compute(id, (key, old) -> {
            if (old == null) return new Generation(UUID.randomUUID());
            if (enabled && offset == 0 && System.nanoTime() - old.started() >= dataTtlNanos)
                return new Generation(old.structure());
            return old;
        });
        var shape = new Structure(id, entry.relation(), entry.version(), entry.name(), generation.structure());
        var definition = enabled ? structures.get(shape, this::inspect) : inspect(shape);
        var table = definition.table();
        // 기본 키가 없으면 조회마다 행 순서가 달라질 수 있어 한 번에 조회
        int initial = table.primary().isEmpty() ? max : Math.min(first, max);
        int batch = Math.max(initial, 2000);
        if (offset != 0 && (offset < initial || (offset - initial) % batch != 0))
            throw Problem.invalid("조회 범위를 확인하세요.");
        int size = offset == 0 ? initial : Math.min(max - offset, batch);
        // 추가 조회 중 데이터나 담당자가 바뀌면 이전 권한으로 받은 행과 새 행을 섞지 않도록 확인
        String current = Records.digest(json.writeValueAsBytes(List.of(generation.data(), entry, definition.columns(),
                actor.id(), actor.admin(), grants.mappings(), new TreeMap<>(grants.attributes()),
                new TreeSet<>(grants.assignedKeys()))));
        if (offset > 0 && !current.equals(snapshot)) throw Problem.conflict();
        var key = new Block(shape, generation.data(), definition.columns(), offset);
        var slice = enabled ? blocks.get(key, ignored -> load(table, size, offset)) : load(table, size, offset);
        if (generation != generations.getIfPresent(id)) throw Problem.conflict();
        return new View(table, slice, current);
    }

    private Definition inspect(Structure shape) {
        return Jdbc.connection(crud.pool(), c -> {
            var table = metadata.inspect(c, shape.name());
            if (table.relation() != shape.relation()) throw Problem.conflict();
            byte[] columns = json.writeValueAsBytes(table.columns());
            return new Definition(table, Records.digest(columns),
                    1024 + 2 * (columns.length + json.writeValueAsBytes(table.constraints()).length));
        });
    }

    private Slice load(TableInfo table, int size, int offset) {
        return Jdbc.connection(crud.pool(), c -> {
            var rows = repo.page(c, table, size + 1, offset);
            var values = rows.stream().limit(size)
                    .map(row -> new CachedRow(Collections.unmodifiableMap(row), Records.revision(table.relation(), row)))
                    .toList();
            return new Slice(values, rows.size() > size);
        });
    }
}
