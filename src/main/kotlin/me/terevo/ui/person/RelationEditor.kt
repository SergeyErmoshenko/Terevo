package me.terevo.ui.person

import me.terevo.domain.DomainError
import me.terevo.domain.Outcome
import me.terevo.domain.command.*
import me.terevo.domain.invariant.ValidationWarning
import me.terevo.domain.model.*

class RelationEditor(
    private val commandBus: CommandBus,
) {
    fun search(query: String): List<Person> {
        val normalized = query.trim().lowercase()
        return commandBus.tree.value.persons.values
            .filter { normalized.isEmpty() || normalized in it.name.display.lowercase() }
            .sortedWith(compareBy({ it.name.sortKey }, { it.id.value }))
    }

    fun addParent(parent: PersonId, child: PersonId, kind: ParentKind): RelationResult =
        executeRelation(ParentChild.of(parent = parent, child = child, kind = kind))

    // The second parent is now pre-filled with the parent's spouse, so it can already be recorded on
    // an existing child (or be the chosen child) - a link that would make the whole batch fail. Such
    // a second parent is dropped rather than failing the relation the user actually asked for.
    fun addChild(parent: PersonId, child: PersonId, kind: ParentKind, secondParent: PersonId? = null): RelationResult {
        val extraParent = secondParent?.takeIf {
            it != child && it != parent && it !in commandBus.tree.value.parentsOf(child)
        }
        return executeRelations(
            listOfNotNull(
                ParentChild.of(parent = parent, child = child, kind = kind),
                extraParent?.let { ParentChild.of(parent = it, child = child, kind = kind) },
            ),
        )
    }

    fun addSpouse(
        first: PersonId,
        second: PersonId,
        status: MarriageStatus = MarriageStatus.MARRIED,
        since: EventDate = EventDate.Unknown,
        place: Place? = null,
    ): RelationResult =
        executeRelation(Marriage.of(first = first, second = second, since = since, status = status, place = place))

    fun addParentWithPerson(parent: Person, child: PersonId, kind: ParentKind): RelationResult =
        executeCreatedPerson(parent, listOf(ParentChild.of(parent = parent.id, child = child, kind = kind)))

    fun addChildWithPerson(
        child: Person,
        parent: PersonId,
        kind: ParentKind,
        secondParent: PersonId? = null,
    ): RelationResult = executeCreatedPerson(
        child,
        listOfNotNull(
            ParentChild.of(parent = parent, child = child.id, kind = kind),
            secondParent?.let { ParentChild.of(parent = it, child = child.id, kind = kind) },
        ),
    )

    fun addSpouseWithPerson(
        spouse: Person,
        person: PersonId,
        status: MarriageStatus = MarriageStatus.MARRIED,
        since: EventDate = EventDate.Unknown,
        place: Place? = null,
    ): RelationResult = executeCreatedPerson(
        spouse,
        listOf(Marriage.of(first = person, second = spouse.id, since = since, status = status, place = place)),
    )

    fun remove(id: RelationId): RelationResult = execute(RemoveRelation(id))

    fun changeParentKind(id: RelationId, kind: ParentKind): RelationResult {
        val relation = commandBus.tree.value.relation(id) as? ParentChild
            ?: return RelationResult.Error("Связь родитель — ребёнок не найдена")
        val changed = when (val value = relation.with(kind)) {
            is Outcome.Ok -> value.value
            is Outcome.Err -> return RelationResult.Error(value.error.toRelationMessage(commandBus.tree.value))
        }
        return execute(Batch(listOf(RemoveRelation(id), AddRelation(changed))))
    }

    private fun executeCreatedPerson(
        person: Person,
        relations: List<Outcome<me.terevo.domain.model.Relation>>,
    ): RelationResult = when (val combined = combine(relations)) {
        is Outcome.Ok -> execute(Batch(listOf(AddPerson(person)) + combined.value.map(::AddRelation)))
        is Outcome.Err -> RelationResult.Error(combined.error.toRelationMessage(commandBus.tree.value))
    }

    private fun executeRelation(relation: Outcome<me.terevo.domain.model.Relation>): RelationResult =
        executeRelations(listOf(relation))

    private fun executeRelations(relations: List<Outcome<me.terevo.domain.model.Relation>>): RelationResult =
        when (val combined = combine(relations)) {
            is Outcome.Ok -> execute(Batch(combined.value.map(::AddRelation)))
            is Outcome.Err -> RelationResult.Error(combined.error.toRelationMessage(commandBus.tree.value))
        }

    private fun combine(
        relations: List<Outcome<me.terevo.domain.model.Relation>>,
    ): Outcome<List<me.terevo.domain.model.Relation>> {
        val result = mutableListOf<me.terevo.domain.model.Relation>()
        for (relation in relations) {
            when (relation) {
                is Outcome.Ok -> result.add(relation.value)
                is Outcome.Err -> return Outcome.Err(relation.error)
            }
        }
        return Outcome.Ok(result)
    }

    private fun execute(command: Command): RelationResult = when (val result = commandBus.execute(command)) {
        is Outcome.Ok -> RelationResult.Success(result.value)
        is Outcome.Err -> RelationResult.Error(result.error.toRelationMessage(commandBus.tree.value))
    }
}

sealed interface RelationResult {
    data class Success(val warnings: List<ValidationWarning>) : RelationResult
    data class Error(val message: String) : RelationResult
}

fun DomainError.toRelationMessage(tree: FamilyTree): String = when (this) {
    is DomainError.Link.SelfRelation -> "Человек не может состоять в связи с самим собой"
    is DomainError.Link.Duplicate -> "Такая связь уже существует"
    is DomainError.Link.TooManyBiologicalParents -> "У человека уже есть два биологических родителя"
    is DomainError.Link.MarriageEndsBeforeStart -> "Дата окончания брака не может быть раньше даты начала"
    is DomainError.Link.SpouseParentChildConflict ->
        "Эти люди уже связаны как супруги или как родитель и ребёнок — обе связи одновременно недопустимы"

    is DomainError.Link.CycleDetected -> {
        val names = path.map { tree.person(it)?.name?.display ?: it.toString() }
        "Эта связь создаст цикл (${names.joinToString(" → ")})"
    }

    is DomainError.Missing.Person -> "Человек не найден"
    is DomainError.Missing.Relation -> "Связь не найдена"
    is DomainError.Missing.Event -> "Событие не найдено"

    is DomainError.Tree.PersonAlreadyExists -> "Человек с таким идентификатором уже существует"
    is DomainError.Tree.RelationAlreadyExists -> "Связь с таким идентификатором уже существует"
    is DomainError.Tree.EventAlreadyExists -> "Событие с таким идентификатором уже существует"

    is DomainError.Storage.Failure -> "Ошибка при записи проекта: ${reason}"
    is DomainError.Storage.CorruptedRecord -> "Повреждённая запись (${table}): ${reason}"
    is DomainError.Project.AlreadyExists -> "Проект по этому пути уже существует"
    is DomainError.Project.NotFound -> "Файл проекта не найден"
    is DomainError.Project.NotAProject -> "Это не файл проекта Terevo"
    is DomainError.Project.Corrupted -> "Файл проекта повреждён: ${reason}"
    is DomainError.Project.SchemaTooNew -> "Файл создан более новой версией Terevo — обновите приложение"
    is DomainError.Project.Locked -> "Проект уже открыт в другом окне"

    is DomainError.Name.Blank -> "Имя не может быть пустым"
    is DomainError.Name.MaidenNameRequiresFemaleGender -> "Девичья фамилия может быть только у женщины"
    is DomainError.Date.InvalidFormat -> "Непонятный формат даты: «${value}»"
    is DomainError.Date.RangeReversed -> "Конечная дата не может быть раньше начальной"
    is DomainError.Date.DeathBeforeBirth -> "Дата смерти не может быть раньше даты рождения"
    is DomainError.Place.Blank -> "Название места не может быть пустым"
    is DomainError.CustomField.BlankKey -> "У дополнительного поля должно быть название"
    is DomainError.Media.Duplicate -> "Такое фото уже добавлено"
    is DomainError.Event.BlankType -> "У события должен быть тип"
    is DomainError.Event.NoParticipants -> "У события должен быть хотя бы один участник"
    is DomainError.Event.DuplicateParticipant -> "Участник события повторяется"

    is DomainError.History.NothingToUndo, is DomainError.History.NothingToRedo -> "Нечего отменять или повторять"
    else -> "Не удалось изменить связь ($this)"
}
