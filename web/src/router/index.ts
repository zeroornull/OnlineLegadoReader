import { createRouter, createWebHistory } from 'vue-router'
import { useAuthStore } from '../stores/auth'
import LoginView from '../views/LoginView.vue'
import BookshelfView from '../views/BookshelfView.vue'
import SourcesView from '../views/SourcesView.vue'
import LocalUploadView from '../views/LocalUploadView.vue'
import ReaderView from '../views/ReaderView.vue'
import SettingsView from '../views/SettingsView.vue'
import AdminView from '../views/AdminView.vue'

const router = createRouter({
  history: createWebHistory(),
  scrollBehavior: () => ({ top: 0 }),
  routes: [
    { path: '/', redirect: '/bookshelf' },
    { path: '/login', name: 'login', component: LoginView, meta: { public: true } },
    { path: '/bookshelf', name: 'bookshelf', component: BookshelfView },
    { path: '/sources', name: 'sources', component: SourcesView },
    { path: '/local-upload', name: 'local-upload', component: LocalUploadView },
    { path: '/settings', name: 'settings', component: SettingsView },
    {
      path: '/read/:bookId',
      name: 'reader',
      component: ReaderView,
      meta: { fullscreen: true },
    },
    {
      path: '/admin',
      name: 'admin',
      component: AdminView,
      meta: { requiresAdmin: true },
    },
    { path: '/:pathMatch(.*)*', redirect: '/bookshelf' },
  ],
})

router.beforeEach((to) => {
  const auth = useAuthStore()
  if (!to.meta.public && !auth.isAuthenticated) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  if (to.meta.public && auth.isAuthenticated && to.name === 'login') {
    return { name: 'bookshelf' }
  }
  if (to.meta.requiresAdmin && !auth.isAdmin) {
    return { name: 'bookshelf' }
  }
  return true
})

export default router
