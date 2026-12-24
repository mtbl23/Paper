package ca.spottedleaf.moonrise.common.list;

import it.unimi.dsi.fastutil.shorts.Short2ShortOpenHashMap;
import java.util.Arrays;

public final class ShortList {

    /**
     * The map from value to index is only needed to change single values. Most lists belong to chunk sections that are counted once and
     * never changed, so the map is not created before the first change.
     */
    public static final boolean LAZY_MAP = !Boolean.getBoolean("opt.tickListLazyMap.off");
    private static final boolean CHECK = Boolean.getBoolean("opt.tickListLazyMap.check");

    private Short2ShortOpenHashMap map = LAZY_MAP ? null : createMap(0); // null: not created yet

    private static final short[] EMPTY_LIST = new short[0];

    private short[] byIndex = EMPTY_LIST;
    private short count;

    private static Short2ShortOpenHashMap createMap(final int capacity) {
        final Short2ShortOpenHashMap map = new Short2ShortOpenHashMap(capacity);
        map.defaultReturnValue(Short.MIN_VALUE);
        return map;
    }

    private Short2ShortOpenHashMap getMap() {
        Short2ShortOpenHashMap map = this.map;
        if (map == null) {
            final int count = (int)this.count;
            map = createMap(count + 1);
            for (int i = 0; i < count; ++i) {
                if (map.put(this.byIndex[i], (short)i) != Short.MIN_VALUE && CHECK) {
                    throw new IllegalStateException("Value " + this.byIndex[i] + " is in the list twice");
                }
            }
            this.map = map;
        }
        return map;
    }

    public int size() {
        return (int)this.count;
    }

    public short getRaw(final int index) {
        return this.byIndex[index];
    }

    public void setMinCapacity(final int len) {
        if (len <= 0) {
            return;
        }
        final short[] byIndex = this.byIndex;
        if (byIndex.length < len) {
            this.byIndex = Arrays.copyOf(byIndex, len);
        }
        if (this.map != null) {
            this.map.ensureCapacity(len);
        }
    }

    public boolean add(final short value) {
        final int count = (int)this.count;
        final short currIndex = this.getMap().putIfAbsent(value, (short)count);

        if (currIndex != Short.MIN_VALUE) {
            return false; // already in this list
        }

        this.append(value);
        return true;
    }

    /**
     * Adds a value that is known not to be in this list.
     */
    public void addNew(final short value) {
        if (this.map == null) {
            this.append(value);
        } else {
            this.add(value);
        }
    }

    private void append(final short value) {
        final int count = (int)this.count;
        short[] list = this.byIndex;

        if (list.length == count) {
            // resize required
            list = this.byIndex = Arrays.copyOf(list, (int)Math.max(4L, count * 2L)); // overflow results in negative
        }

        list[count] = value;
        this.count = (short)(count + 1);
    }

    public boolean remove(final short value) {
        final Short2ShortOpenHashMap map = this.getMap();
        final short index = map.remove(value);
        if (index == Short.MIN_VALUE) {
            return false;
        }

        // move the entry at the end to this index
        final short endIndex = --this.count;
        final short end = this.byIndex[endIndex];
        if (index != endIndex) {
            // not empty after this call
            map.put(end, index);
        }
        this.byIndex[(int)index] = end;
        this.byIndex[(int)endIndex] = (short)0;

        return true;
    }

    public void clear() {
        this.count = (short)0;
        if (LAZY_MAP) {
            this.map = null;
        } else {
            this.map.clear();
        }
    }
}
