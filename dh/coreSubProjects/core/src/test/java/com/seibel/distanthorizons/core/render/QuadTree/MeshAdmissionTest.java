package com.seibel.distanthorizons.core.render.QuadTree;

import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.pos.blockPos.DhBlockPos2D;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class MeshAdmissionTest {
    @Test public void continuousCoarseRefreshesCannotStarveFineZoomChildren() throws Exception {
        LodQuadTree tree = allocate(LodQuadTree.class);
        List<LodRenderSection> candidates = new ArrayList<>();
        for (int i = 0; i < 40; i++) candidates.add(section(4, i, true));
        for (int i = 0; i < 40; i++) candidates.add(section(0, i, false));
        List<LodRenderSection> selected = tree.selectMeshes(DhBlockPos2D.ZERO, candidates, 10);
        assertEquals(10, selected.size());
        assertEquals(8, selected.stream().filter(section -> !section.canRender()).count());
        assertTrue(selected.get(4).canRender());
        assertTrue(selected.get(9).canRender());
    }

    @Test public void heldZoomFinishesDespiteCoarseRefreshesReturningEveryTick() throws Exception {
        LodQuadTree tree = allocate(LodQuadTree.class);
        List<LodRenderSection> candidates = new ArrayList<>();
        for (int i = 0; i < 40; i++) candidates.add(section(4, i, true));
        for (int i = 0; i < 40; i++) candidates.add(section(0, i, false));
        Field share = LodQuadTree.class.getDeclaredField("missingMeshAdmissions");
        share.setAccessible(true);
        for (int tick = 0; tick < 5; tick++) {
            for (LodRenderSection section : tree.selectMeshes(DhBlockPos2D.ZERO, candidates, 10)) {
                boolean missing = !section.canRender();
                share.setInt(tree, missing ? Math.min(4, share.getInt(tree) + 1) : 0);
                if (missing) candidates.remove(section);
            }
        }
        assertEquals("Every missing zoom child must finish while all coarse refresh candidates remain", 40, candidates.size());
        assertTrue(candidates.stream().allMatch(LodRenderSection::canRender));
    }
    @Test public void singleFreeSlotRespectsPreviouslyAdmittedMissingWork() throws Exception {
        LodQuadTree tree = allocate(LodQuadTree.class);
        List<LodRenderSection> candidates = new ArrayList<>();
        LodRenderSection refresh = section(4, 0, true), missing = section(0, 0, false);
        candidates.add(refresh);
        candidates.add(missing);
        Field share = LodQuadTree.class.getDeclaredField("missingMeshAdmissions");
        share.setAccessible(true);
        for (int admitted = 0; admitted < 4; admitted++) {
            share.setInt(tree, admitted);
            assertSame(missing, tree.selectMeshes(DhBlockPos2D.ZERO, candidates, 1).get(0));
            assertEquals("Selection alone must not consume the admission share", admitted, share.getInt(tree));
        }
        share.setInt(tree, 4);
        assertSame(refresh, tree.selectMeshes(DhBlockPos2D.ZERO, candidates, 1).get(0));
    }

    @Test public void cachedStartupFillsEverySlotAndRetainsCoarseCoverageOrder() throws Exception {
        LodQuadTree tree = allocate(LodQuadTree.class);
        List<LodRenderSection> candidates = new ArrayList<>();
        for (int detail = 0; detail < 5; detail++) candidates.add(section(detail, 0, false));
        List<LodRenderSection> selected = tree.selectMeshes(DhBlockPos2D.ZERO, candidates, 7);
        assertEquals(5, selected.size());
        assertEquals(DhSectionPos.SECTION_BLOCK_DETAIL_LEVEL + 4, DhSectionPos.getDetailLevel(selected.get(0).pos));
        assertEquals(DhSectionPos.SECTION_BLOCK_DETAIL_LEVEL, DhSectionPos.getDetailLevel(selected.get(4).pos));
        for (LodRenderSection candidate : candidates) ((TestSection)candidate).buffered = true;
        assertEquals(5, tree.selectMeshes(DhBlockPos2D.ZERO, candidates, 7).size());
    }

    @Test public void boundedSelectionPrioritizesNearestMissingSectionsAtSameDetail() throws Exception {
        LodQuadTree tree = allocate(LodQuadTree.class);
        List<LodRenderSection> candidates = new ArrayList<>();
        for (int x = 100; x >= 0; x--) candidates.add(section(0, x, false));
        List<LodRenderSection> selected = tree.selectMeshes(DhBlockPos2D.ZERO, candidates, 7);
        assertEquals(7, selected.size());
        for (int x = 0; x < 7; x++) assertEquals(candidates.get(100 - x), selected.get(x));
    }

    private static LodRenderSection section(int detail, int x, boolean buffered) throws Exception {
        TestSection section = allocate(TestSection.class);
        Field pos = LodRenderSection.class.getDeclaredField("pos");
        pos.setAccessible(true);
        pos.setLong(section, DhSectionPos.encode((byte)(DhSectionPos.SECTION_BLOCK_DETAIL_LEVEL + detail), x, 0));
        section.buffered = buffered;
        return section;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        Field access = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        access.setAccessible(true);
        Object allocator = access.get(null);
        return type.cast(allocator.getClass().getMethod("allocateInstance", Class.class).invoke(allocator, type));
    }

    private static final class TestSection extends LodRenderSection {
        boolean buffered;
        TestSection() { super(0L, null, null, null); }
        @Override public boolean canRender() { return buffered; }
    }
}