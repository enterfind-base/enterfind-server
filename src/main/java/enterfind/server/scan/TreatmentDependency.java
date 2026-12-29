package enterfind.server.scan;

import java.util.List;

/**
 * Says that a treatment works on what other treatments of the same item produced, instead of only on
 * the file. Declared on {@link Treatments}; {@link enterfind.server.dao.TreatmentDao} applies it.
 *
 * <p>The same for every dependency:
 *
 * <ul>
 *   <li><b>Adding</b> the dependent treatment to a data source that has none of its sources adds the
 *       first one too. Without it, the dependent would never have anything to work on.</li>
 *   <li><b>Removing</b> the last source removes the dependent. Removing one of several runs the
 *       dependent again with what remains.</li>
 *   <li><b>New output</b> from a source runs the dependent again for that item, also when it is being
 *       processed at that moment.</li>
 * </ul>
 *
 * @param sources whose output it uses. The first is the one enabled automatically
 * @param waitFor when an item's row may be claimed
 */
public record TreatmentDependency(List<Treatments> sources, WaitFor waitFor) {

    public enum WaitFor {
        /**
         * A source has to be DONE. When a source fails for good the dependent fails with it: it could
         * never run, and would wait without explanation.
         */
        SUCCESS,
        /**
         * No source may have work left for the item. A source that failed for good, or that doesn't
         * apply to the item, isn't waited for: what the others produced is still worth using.
         */
        NOTHING_PENDING
    }

    static TreatmentDependency onSuccessOf(Treatments source) {
        return new TreatmentDependency(List.of(source), WaitFor.SUCCESS);
    }

    static TreatmentDependency onWhateverComesFrom(Treatments... sources) {
        return new TreatmentDependency(List.of(sources), WaitFor.NOTHING_PENDING);
    }
}
