import {get, post} from './http'
import type {ExportFilterSchemaResponse, ExportJobInput, ExportFilterOption, TaxUnitOption} from '@/types/export-filter'
import type {Job} from '@/types/job'
import type {TaskJobCreateRequest} from '@/types/task'

export function options(provider: string): Promise<ExportFilterOption[]> {
    return get<ExportFilterOption[]>(`/export-filter-options?provider=${encodeURIComponent(provider)}`)
}

export function taxUnits(): Promise<TaxUnitOption[]> {
    return get<TaxUnitOption[]>('/export-filter-options/tax-units')
}

export function schema(taskId: number | string): Promise<ExportFilterSchemaResponse> {
    return get<ExportFilterSchemaResponse>(`/tasks/${taskId}/export-filter-schema`)
}

export function launch(taskId: number | string, input: ExportJobInput): Promise<Job> {
    const request: TaskJobCreateRequest = {jobType: 'EXPORT', input}
    return post<Job>(`/tasks/${taskId}/jobs`, request)
}

export const exportFilterApi = {
    options,
    taxUnits,
    schema,
    launch
}
