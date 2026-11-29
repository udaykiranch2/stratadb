package dev.stratadb.storage;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

final class Compaction {
    record Selection(int first, List<SsTable> tables) {}
    private record Head(Entry entry, SsTable.Cursor cursor) {}

    private Compaction() {}

    static Selection select(List<SsTable> tables, int width) {
        int cheapest = -1;
        long cheapestBytes = Long.MAX_VALUE;
        for (int first = 0; first <= tables.size() - width; first++) {
            List<SsTable> group = tables.subList(first, first + width);
            long smallest = Long.MAX_VALUE;
            long largest = 0;
            long total = 0;
            for (SsTable table : group) {
                long size = table.size();
                smallest = Math.min(smallest, size);
                largest = Math.max(largest, size);
                total += size;
            }
            if (largest - smallest <= smallest) {
                return new Selection(first, List.copyOf(group));
            }
            if (total < cheapestBytes) {
                cheapest = first;
                cheapestBytes = total;
            }
        }
        // Bound read amplification when the data does not produce similar-sized tables.
        if (tables.size() >= 3 * width && cheapest >= 0) {
            return new Selection(cheapest, List.copyOf(tables.subList(cheapest, cheapest + width)));
        }
        return null;
    }

    static SsTable merge(Path directory, Selection selection) throws IOException {
        try (var input = new MergeInput(selection.tables())) {
            long estimatedKeys = selection.tables().stream().mapToLong(SsTable::count).sum();
            return SsTable.write(directory, estimatedKeys, () -> input.next(selection.first() == 0));
        }
    }

    private static final class MergeInput implements AutoCloseable {
        private final List<SsTable.Cursor> cursors = new ArrayList<>();
        private final PriorityQueue<Head> heads = new PriorityQueue<>(
                Comparator.comparing((Head head) -> head.entry().key())
                        .thenComparing(Comparator.comparingLong((Head head) -> head.entry().sequence()).reversed()));

        MergeInput(List<SsTable> tables) throws IOException {
            try {
                for (SsTable table : tables) {
                    SsTable.Cursor cursor = table.cursor();
                    cursors.add(cursor);
                    advance(cursor);
                }
            } catch (IOException failure) {
                try {
                    close();
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        private void advance(SsTable.Cursor cursor) throws IOException {
            Entry next = cursor.next();
            if (next != null) {
                heads.add(new Head(next, cursor));
            }
        }

        Entry next(boolean coversOldest) throws IOException {
            while (!heads.isEmpty()) {
                Head latest = heads.remove();
                advance(latest.cursor());
                String key = latest.entry().key();
                while (!heads.isEmpty() && heads.peek().entry().key().equals(key)) {
                    advance(heads.remove().cursor());
                }
                if (!coversOldest || latest.entry().value() != null) {
                    return latest.entry();
                }
            }
            return null;
        }

        @Override
        public void close() throws IOException {
            IOException failure = null;
            for (SsTable.Cursor cursor : cursors) {
                try {
                    cursor.close();
                } catch (IOException problem) {
                    if (failure == null) {
                        failure = problem;
                    } else {
                        failure.addSuppressed(problem);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
