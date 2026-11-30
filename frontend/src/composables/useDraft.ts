import { watch, type Ref } from 'vue'
import { readDraft, saveDraft } from '../domain/localDraft'
export function useDraft(key: () => string, value: Ref<string>) {
  let current = ''
  watch(key, next => { if (current) saveDraft(current, value.value); current = next; value.value = readDraft(next) }, { immediate: true, flush: 'sync' })
  watch(value, text => { if (current) saveDraft(current, text) }, { flush: 'sync' })
}
