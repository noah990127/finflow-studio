import { defineStore } from 'pinia'
import { api, type Project } from '../api/client'
import { personalSpace } from '../domain/personalStart'
import { dailyDrafts } from '../domain/dailyDrafts'

export const useProjectsStore = defineStore('projects', {
  state: () => ({
    projects: [] as Project[],
    current: null as Project | null,
    loading: false,
    error: '',
    loadSequence: 0,
    daily: dailyDrafts(''),
  }),
  actions: {
    async initialize(account = '') {
      this.daily = dailyDrafts(account)
      const sequence = ++this.loadSequence
      this.loading = true
      this.error = ''
      try {
        const projects = await api.listProjects()
        if (sequence !== this.loadSequence) return
        this.projects = projects
        this.daily.restrict(projects)
        this.home()
      } catch (error) {
        if (sequence !== this.loadSequence) return
        this.error = error instanceof Error ? error.message : '暂时无法打开工作空间'
      } finally {
        if (sequence === this.loadSequence) this.loading = false
      }
    },
    home() {
      this.current = personalSpace(this.projects)
    },
    reset() {
      this.daily = dailyDrafts('')
      this.loadSequence += 1
      this.projects = []
      this.current = null
      this.loading = false
      this.error = ''
    },
    async refresh(selectId?: string) {
      const sequence = ++this.loadSequence
      const projects = await api.listProjects()
      if (sequence !== this.loadSequence) return
      const target = selectId ? projects.find(item => item.id === selectId) : projects.find(item => item.id === this.current?.id)
      this.projects = projects
      this.daily.restrict(projects)
      this.current = target ?? personalSpace(projects)
    },
    select(project: Project) {
      this.loadSequence += 1
      this.current = project
    },
    async ensurePersonalSpace() {
      const sequence = this.loadSequence
      const project = await api.ensurePersonalSpace()
      if (sequence !== this.loadSequence || !project.personalSpace || project.status !== 'ACTIVE')
        throw new Error('个人空间已变化，请重新核对后再开始。')
      this.loadSequence += 1
      this.projects = [project, ...this.projects.filter(item => item.id !== project.id)]
      this.daily.restrict(this.projects)
      this.current = project
      return project
    },
    async create(name: string, description = '') {
      const sequence = this.loadSequence
      const project = await api.createProject(name, description)
      if (sequence !== this.loadSequence) throw new Error('工作空间已切换，请刷新后核对项目。')
      this.loadSequence += 1
      this.projects = [project, ...this.projects]
      this.daily.restrict(this.projects)
      this.current = project
      return project
    },
    async update(id: string, name: string, description = '') {
      const project = await api.updateProject(id, name, description)
      this.projects = this.projects.map(item => item.id === id ? project : item)
      this.daily.restrict(this.projects)
      if (this.current?.id === id) this.current = project
      return project
    },
    async delete(id: string) {
      await api.deleteProject(id)
      this.projects = this.projects.filter(item => item.id !== id)
      this.daily.restrict(this.projects)
      if (this.current?.id === id) this.home()
    },
  },
})
